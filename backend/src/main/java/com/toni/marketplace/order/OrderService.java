package com.toni.marketplace.order;

import com.toni.marketplace.audit.AuditAction;
import com.toni.marketplace.common.PaymentDeclinedException;
import com.toni.marketplace.audit.AuditService;
import com.toni.marketplace.audit.AuditTargetType;
import com.toni.marketplace.item.Item;
import com.toni.marketplace.item.ItemRepository;
import com.toni.marketplace.item.ItemStatus;
import com.toni.marketplace.notification.NotificationService;
import com.toni.marketplace.notification.NotificationType;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class OrderService {

  private static final int MAX_KEY_LENGTH = 64;

  private final OrderRepository orders;
  private final ItemRepository items;
  private final IdempotencyKeyService idempotency;
  private final PaymentService payments;
  /**
   * The transactional creation step. A separate bean (not a method on this
   * class) so the {@code @Transactional} proxy actually applies — calling a
   * {@code @Transactional} method on {@code this} would bypass the proxy and
   * silently drop the transaction (see {@link OrderCreationService}).
   */
  private final OrderCreationService creation;
  private final OrderMetrics metrics;
  private final AuditService audit;
  private final NotificationService notifications;
  private final Clock clock;
  private final HandoverAttemptService handoverAttempts;
  private final HandoverProperties handoverProperties;
  private final PaymentAttemptRecorder paymentAttempts;
  private final SellerPayoutService payouts;

  /**
   * Generic buyer-facing note for a declined last payment attempt
   * (backlog #211): fixed wording, no PSP internals — no decline
   * reason, no payment token, no idempotency key ever reaches the buyer.
   */
  static final String LAST_PAYMENT_FAILURE_NOTE =
      "Your last payment attempt was declined; no charge was made. "
          + "You can try a different payment method.";

  @Autowired
  public OrderService(OrderRepository orders, ItemRepository items,
                     IdempotencyKeyService idempotency, PaymentService payments,
                     OrderCreationService creation, OrderMetrics metrics,
                     AuditService audit, NotificationService notifications,
                     Clock clock, HandoverAttemptService handoverAttempts,
                     HandoverProperties handoverProperties,
                     PaymentAttemptRecorder paymentAttempts,
                     SellerPayoutService payouts) {
    this.orders = orders;
    this.items = items;
    this.idempotency = idempotency;
    this.payments = payments;
    this.creation = creation;
    this.metrics = metrics;
    this.audit = audit;
    this.notifications = notifications;
    this.clock = clock;
    this.handoverAttempts = handoverAttempts;
    this.handoverProperties = handoverProperties;
    this.paymentAttempts = paymentAttempts;
    this.payouts = payouts;
  }

  /** Constructor for direct unit tests that do not assert on notifications. */
  public OrderService(OrderRepository orders, ItemRepository items,
                     IdempotencyKeyService idempotency, PaymentService payments,
                     OrderCreationService creation, OrderMetrics metrics,
                     AuditService audit, Clock clock) {
    this(orders, items, idempotency, payments, creation, metrics, audit,
        NotificationService.noop(), clock, null, null, null, null);
  }

  /** Legacy constructor for direct unit tests that do not assert on metrics. */
  public OrderService(OrderRepository orders, ItemRepository items,
                     IdempotencyKeyService idempotency, PaymentService payments,
                     OrderCreationService creation) {
    this(orders, items, idempotency, payments, creation, OrderMetrics.noop(),
        AuditService.noop(), Clock.systemDefaultZone());
  }

  /**
   * Clock accessor with a system fallback, mirroring {@link #metrics()}:
   * direct unit tests that construct this service by hand must never fail
   * on the clock.
   */
  private Clock clock() {
    return clock != null ? clock : Clock.systemDefaultZone();
  }

  /**
   * Audit accessor with a no-op fallback, mirroring {@link #metrics()}:
   * direct unit tests that construct this service by hand must never fail
   * on the trail.
   */
  private AuditService audit() {
    return audit != null ? audit : AuditService.noop();
  }

  /**
   * Notifications accessor with a no-op fallback, mirroring
   * {@link #audit()}: direct unit tests that construct this service by
   * hand must never fail on the notification write.
   */
  private NotificationService notifications() {
    return notifications != null ? notifications : NotificationService.noop();
  }

  /**
   * Metrics accessor with a no-op fallback, mirroring AuthService:
   * Mockito {@code @InjectMocks} in older unit tests constructs this
   * service without an OrderMetrics mock, leaving the field null —
   * counting must never break an order transition.
   */
  private OrderMetrics metrics() {
    return metrics != null ? metrics : OrderMetrics.noop();
  }

  /**
   * Handover policy accessor with a defaults fallback, mirroring
   * {@link #metrics()}: direct unit tests that construct this service by
   * hand get the documented default policy (5 attempts, 15-minute lock).
   */
  private HandoverProperties handoverProps() {
    return handoverProperties != null ? handoverProperties : new HandoverProperties();
  }

  /**
   * Records one failed handover-code presentation durably (backlog
   * #179). Delegates to {@link HandoverAttemptService}'s REQUIRES_NEW
   * transaction so the count survives this transaction's rollback on
   * the 400. Hand-built unit-test services have no recorder bean; their
   * failure counting is skipped (documented — the MockMvc suite pins
   * the durable behaviour against the real bean).
   */
  private void recordHandoverFailure(Long orderId) {
    if (handoverAttempts != null) {
      handoverAttempts.recordFailure(orderId, handoverProps().getMaxAttempts(),
          handoverProps().getLockDuration(), clock().instant());
    }
  }

  /**
   * Payment-attempt recorder accessor with a skip fallback, mirroring
   * {@link #recordHandoverFailure}: hand-built unit-test services have
   * no recorder bean, and their attempt recording / note enrichment is
   * skipped (the MockMvc suite pins the durable behaviour against the
   * real bean).
   */
  private PaymentAttemptRecorder paymentAttempts() {
    return paymentAttempts;
  }

  /**
   * Buyer-facing payment-failure enrichment (backlog #211): a
   * still-PENDING order whose latest recorded attempt was DECLINED
   * carries the generic {@link #LAST_PAYMENT_FAILURE_NOTE}; every other
   * DTO passes through untouched. Applied ONLY on the buyer read paths
   * ({@link #getOrderFor} for the buyer themself and {@link #listOrders})
   * — seller and ADMIN reads share {@link OrderDto#from(Order)} and stay
   * note-free.
   */
  private OrderDto withPaymentFailureNote(OrderDto dto) {
    if (dto.status() != OrderStatus.PENDING || paymentAttempts() == null) {
      return dto;
    }
    return paymentAttempts().findLatest(dto.id())
        .filter(a -> a.getOutcome() == PaymentAttempt.Outcome.DECLINED)
        .map(a -> dto.withLastPaymentFailure(LAST_PAYMENT_FAILURE_NOTE))
        .orElse(dto);
  }

  /** SHA-256 hex of a handover code — the only form ever stored (backlog #179). */
  private static String handoverHash(String code) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(code.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  /**
   * Mints a fresh 6-digit handover code on the order (backlog #179):
   * stores only its hash, resets the failed-attempt counter and any
   * lock, and returns the plaintext for its single disclosure to the
   * buyer. The order is managed inside the surrounding transaction, so
   * setting the fields persists at flush — no explicit save needed.
   * Backlog #234: the mint also stamps the code's expiry (now +
   * {@code app.orders.handover.ttl}), so a pay-time code and a
   * regenerated code carry the same lifetime.
   * Backlog #345: the expiry is truncated to whole seconds before it
   * is stored. The column is {@code TIMESTAMP} with no fractional
   * precision on both dialects (H2 in MySQL mode, and MySQL itself),
   * and the round trip rounds to the nearest second — a mint at
   * 12:00:00.999999999 with a 1-hour TTL stored 13:00:01, a full
   * second past the intended expiry, so the code wrongly survived
   * its exact-TTL boundary (complete answered 200 instead of 422).
   * Truncating down guarantees the stored expiry never exceeds the
   * intended expiry (at most just under one second early, against
   * a 7-day TTL), and a second-aligned value round-trips exactly.
   */
  private String mintHandoverCode(Order order) {
    String code = String.format("%06d", new SecureRandom().nextInt(1_000_000));
    order.setHandoverCodeHash(handoverHash(code));
    order.setHandoverFailedAttempts(0);
    order.setHandoverLockedUntil(null);
    order.setHandoverCodeExpiresAt(clock().instant().plus(handoverProps().getTtl())
        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
    return code;
  }

  /**
   * Creates an order idempotently, Stripe-style key semantics:
   * <ul>
   *   <li>Same key + same item → the original order is returned; the order
   *       table gains no second row, even across process restarts or client
   *       timeouts.</li>
   *   <li>Same key + different item → 422: the key is bound to the payload
   *       it first carried, so a recycled key cannot silently return the
   *       wrong order.</li>
   *   <li>Missing or blank key → 400; key longer than 64 chars → 400.</li>
   * </ul>
   * The key record and the order live in separate transactions (see
   * {@link IdempotencyKeyService}): a retried request first checks the key,
   * and only a brand-new key reaches order creation.
   */
  public OrderDto createOrder(Long buyerId, Long itemId, String idempotencyKey) {
    String key = validateKey(idempotencyKey);

    IdempotencyKeyService.Reservation reservation;
    try {
      reservation = idempotency.reserve(buyerId, key, itemId);
    } catch (DataIntegrityViolationException e) {
      // Lost the same-key insert race: the winner's reservation has
      // committed; re-read it and act on its state.
      reservation = idempotency.reread(buyerId, key, itemId);
    }

    if (reservation instanceof IdempotencyKeyService.Reservation.Replayed replayed) {
      // Backlog #153: a replay records no timer sample, exactly as it
      // moves no orders.created counter (#93) — see OrderMetrics.
      return getOrder(replayed.record().getOrderId());
    }
    IdempotencyKey record =
        ((IdempotencyKeyService.Reservation.Created) reservation).record();

    // Backlog #153: the create timer starts here, at the fresh-creation
    // attempt — one sample, success or failure, per attempt.
    Timer.Sample sample = metrics().startCreateTimer();
    boolean timerStopped = false;
    try {
      // Runs in its own transaction on the OrderCreationService proxy (see
      // its javadoc): the listing flip and the order insert commit together.
      OrderDto created = creation.create(buyerId, itemId);
      // Count transitions, not calls (#93): only a fresh creation lands
      // here — a replayed key returned above, a failed creation throws.
      metrics().created();
      metrics().stopCreateTimer(sample, true);
      timerStopped = true;
      idempotency.complete(record.getId(), created.id());
      return created;
    } catch (DataIntegrityViolationException e) {
      if (!timerStopped) {
        metrics().stopCreateTimer(sample, false);
      }
      // Lost the uq_order_active_item race: a concurrent request created the
      // item's active order first. The creation transaction rolled back; the
      // client retries with a NEW key (this one is burned as failed).
      idempotency.fail(record.getId());
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "item already has an active order");
    } catch (ObjectOptimisticLockingFailureException e) {
      if (!timerStopped) {
        metrics().stopCreateTimer(sample, false);
      }
      // Lost the item-status race: a concurrent request flipped the item to
      // RESERVED first, bumping its @Version, so this request's status flip
      // failed fast on the stale version. Same outcome as the constraint
      // race above: 409, key burned, client retries with a NEW key.
      idempotency.fail(record.getId());
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "item already has an active order");
    } catch (RuntimeException e) {
      if (!timerStopped) {
        metrics().stopCreateTimer(sample, false);
      }
      idempotency.fail(record.getId());
      throw e;
    }
  }

  @Transactional(readOnly = true)
  public OrderDto getOrder(Long orderId) {
    return orders.findById(orderId)
        .map(OrderDto::from)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
            "idempotency record points at a missing order"));
  }

  /**
   * Lists one buyer's orders (newest first — enforced by the controller's
   * default sort). Scoped strictly to the caller's own {@code buyerId}, so
   * one buyer can never page into another's orders.
   */
  @Transactional(readOnly = true)
  public Page<OrderDto> listOrders(Long buyerId, Pageable pageable) {
    return listOrders(buyerId, null, pageable);
  }

  /**
   * Status-filtered variant of {@link #listOrders(Long, Pageable)}
   * (backlog #123): a {@code null} status keeps the unfiltered behaviour;
   * a non-null status is one of the allowlisted {@link OrderStatus} values
   * (the controller binds the query parameter to the enum, so anything
   * else is rejected 400 before reaching here). Pagination totals reflect
   * the filtered set because the predicate lives in the repository query.
   */
  @Transactional(readOnly = true)
  public Page<OrderDto> listOrders(Long buyerId, OrderStatus status, Pageable pageable) {
    if (status == null) {
      return orders.findByBuyerId(buyerId, pageable)
          .map(OrderDto::from).map(this::withPaymentFailureNote);
    }
    return orders.findByBuyerIdAndStatus(buyerId, status, pageable)
        .map(OrderDto::from).map(this::withPaymentFailureNote);
  }

  /**
   * Lists orders placed on the caller's own listings (newest first —
   * enforced by the controller's default sort). Scoped strictly to listings
   * whose {@code sellerId} is the caller, so a seller can never page into
   * another seller's orders. Unlike {@link #getSellerOrderFor(Long, boolean,
   * Long)}, ADMIN gets no bypass here: admins have
   * {@code GET /api/orders/{id}} for any single order, and expanding the
   * list to "all orders" would change the endpoint's documented scope.
   */
  @Transactional(readOnly = true)
  public Page<OrderDto> listSellerOrders(Long sellerId, Pageable pageable) {
    return listSellerOrders(sellerId, null, pageable);
  }

  /**
   * Status-filtered variant of {@link #listSellerOrders(Long, Pageable)}
   * (backlog #123) — same scoping rules (own listings only, no ADMIN
   * bypass), plus the optional status predicate; {@code null} keeps the
   * unfiltered behaviour.
   */
  @Transactional(readOnly = true)
  public Page<OrderDto> listSellerOrders(Long sellerId, OrderStatus status,
                                         Pageable pageable) {
    if (status == null) {
      return orders.findByItem_SellerId(sellerId, pageable).map(OrderDto::from);
    }
    return orders.findByItem_SellerIdAndStatus(sellerId, status, pageable)
        .map(OrderDto::from);
  }

  /** The {@code [from, to)} instant window of one calendar month. */
  record MonthWindow(YearMonth month, Instant from, Instant to) {}

  /**
   * Month window for {@code now} in {@code zone}: from the first instant
   * of the month containing {@code now} to the first instant of the next
   * month. Package-private and static so the boundary arithmetic is
   * unit-testable with a fixed instant and an explicit zone.
   */
  static MonthWindow monthWindow(Instant now, ZoneId zone) {
    YearMonth month = YearMonth.from(now.atZone(zone));
    Instant from = month.atDay(1).atStartOfDay(zone).toInstant();
    Instant to = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant();
    return new MonthWindow(month, from, to);
  }

  /**
   * Sales summary for one seller (backlog #108): per-status counts and
   * gross over every order on the caller's listings, plus the same
   * headline numbers for the current calendar month. Gross sums the
   * orders' {@code amountCents} price snapshots (see
   * {@link SellerSalesSummaryDto}), so a later listing price edit never
   * rewrites it. Scoped strictly to the caller's listings like
   * {@link #listSellerOrders(Long, Pageable)} — no ADMIN bypass — and a
   * seller with no orders gets zeros, not an error.
   *
   * <p>The month window uses the injected {@link Clock} for "now" and
   * the server-local zone ({@link ZoneId#systemDefault()}) for the
   * calendar boundary, as documented on {@link SellerSalesSummaryDto}.
   */
  @Transactional(readOnly = true)
  public SellerSalesSummaryDto sellerSalesSummary(Long sellerId) {
    MonthWindow window = monthWindow(clock().instant(), ZoneId.systemDefault());
    return SellerSalesSummaryDto.from(
        orders.summarizeBySellerId(sellerId),
        orders.summarizeBySellerIdBetween(sellerId, window.from(), window.to()),
        window.month());
  }

  /**
   * Seller sales CSV export (backlog #159): the caller's own PAID and
   * COMPLETED sales rendered by {@link SellerSalesCsv}. PAID/COMPLETED
   * only — the same rows that count toward the sales summary's gross:
   * PENDING has no capture to book, CANCELLED never happened, and a
   * REFUNDED sale was handed back, so none of them belong in a seller's
   * books export. The optional window mirrors the settlement window
   * (#155): {@code [from, to)} over {@code Order.createdAt}, either side
   * open, an inverted window is a 400. Scoped strictly to the caller's
   * listings like {@link #sellerSalesSummary(Long)} — no ADMIN bypass —
   * and a seller with no qualifying sales gets a header-only file, not
   * an error.
   */
  @Transactional(readOnly = true)
  public String sellerSalesCsv(Long sellerId, Instant from, Instant to) {
    if (from != null && to != null && !from.isBefore(to)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "from must be before to");
    }
    List<Order> rows = orders.findSellerSalesExportRows(sellerId,
        List.of(OrderStatus.PAID, OrderStatus.COMPLETED), from, to);
    return SellerSalesCsv.render(
        rows.stream().map(SellerSalesCsv.Row::from).toList());
  }

  /**
   * Mock-PSP settlement summary for ADMINs (backlog #134): captured /
   * refunded / net totals plus per-status counts, reconciled in aggregate
   * queries over the orders table — the database of record. This
   * deliberately does NOT read {@code PaymentService}'s in-memory
   * counters (lost on restart, and they count invocations, not money):
   * backlog #114 persisted the PSP capture/refund ids on the order rows
   * precisely so this summary survives restarts. An empty orders table
   * yields zeros, not an error. Authorization (ADMIN-only) lives on the
   * controller, mirroring the audit-log read.
   */
  @Transactional(readOnly = true)
  public SettlementSummaryDto settlementSummary() {
    return settlementSummary(null, null);
  }

  /**
   * Windowed settlement summary (backlog #155): the same aggregates as
   * {@link #settlementSummary()}, restricted to orders created in
   * {@code [from, to)} over {@code Order.createdAt} — mirroring the seller
   * window semantics ({@link #summarizeBySellerIdBetween} bounds). Either
   * bound may be null (open side); both null is exactly the all-time
   * summary. The window is an order-activity window over the only
   * timestamps orders carry that mark their creation — there is no
   * {@code paidAt} column, so this is not a PSP value-date window. An
   * inverted window ({@code from} not before {@code to}) is a client
   * error: 400 in the JSON envelope.
   */
  @Transactional(readOnly = true)
  public SettlementSummaryDto settlementSummary(Instant from, Instant to) {
    if (from != null && to != null && !from.isBefore(to)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "from must be before to");
    }
    if (from == null && to == null) {
      return SettlementSummaryDto.from(
          orders.summarizeAll(),
          orders.sumCapturedCents(),
          orders.sumRefundedAmountCents());
    }
    return SettlementSummaryDto.from(
        orders.summarizeAllBetween(from, to),
        orders.sumCapturedCentsBetween(from, to),
        orders.sumRefundedAmountCentsBetween(from, to));
  }

  /**
   * Reads a single order for the buyer who placed it — or for an ADMIN.
   * Unknown id → 404; anyone else → 403. The 403 deliberately mirrors
   * {@link #pay(Long, Long)}: an order id never leaks whether the caller
   * could have paid for it.
   */
  @Transactional(readOnly = true)
  public OrderDto getOrderFor(Long callerId, boolean callerIsAdmin, Long orderId) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!callerIsAdmin && !order.getBuyerId().equals(callerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "order does not belong to you");
    }
    OrderDto dto = OrderDto.from(order);
    // Backlog #211: the failure note is buyer-facing — an ADMIN reading
    // through the bypass gets the plain DTO, like every seller read.
    return callerIsAdmin ? dto : withPaymentFailureNote(dto);
  }

  /**
   * Buyer payment-attempt history (backlog #335): the order's
   * {@code payment_attempt} rows, paginated newest first. Access mirrors
   * {@link #getOrderFor} exactly — the buyer who placed the order, or an
   * ADMIN. Unknown id → 404; anyone else → 403, and that includes the
   * listing's seller: the seller's view stays the seller-orders surface
   * (plus the ADMIN viewer), so a seller probing this buyer endpoint
   * learns nothing about the buyer's payment trail. Rows are
   * {@link PaymentAttemptDto} projections via
   * {@link PaymentAttemptRecorder#listOrderAttempts} — the same shape
   * the ADMIN viewer serves, with no new PSP-internal field.
   */
  @Transactional(readOnly = true)
  public Page<PaymentAttemptDto> listOrderAttempts(Long callerId, boolean callerIsAdmin,
                                                   Long orderId, Pageable pageable) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!callerIsAdmin && !order.getBuyerId().equals(callerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "order does not belong to you");
    }
    return paymentAttempts.listOrderAttempts(orderId, pageable);
  }

  /**
   * Reads a single order for the seller whose listing the order is on — or
   * for an ADMIN. Unknown id → 404; an order on somebody else's listing →
   * 403. The admin bypass mirrors {@link #getOrderFor(Long, boolean, Long)};
   * the list endpoint {@link #listSellerOrders(Long, Pageable)} stays
   * strictly scoped to the caller's own listings even for admins.
   */
  @Transactional(readOnly = true)
  public OrderDto getSellerOrderFor(Long callerId, boolean callerIsAdmin, Long orderId) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!callerIsAdmin && !order.getItem().getSellerId().equals(callerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "order is not on one of your listings");
    }
    return OrderDto.from(order);
  }

  /**
   * Order-scoped PSP idempotency keys (backlog #65): generated once per
   * order transition and stored on the order row, so a retry after a crash
   * between the PSP call and the commit reuses the stored key and the PSP
   * seam replays the original result instead of issuing a second logical
   * capture/refund. Capture and refund keys are distinct strings in
   * distinct namespaces. The order is managed inside the surrounding
   * transaction, so setting the field persists at flush — no explicit save
   * needed.
   */
  private String captureKeyFor(Order order) {
    if (order.getCaptureIdempotencyKey() == null) {
      order.setCaptureIdempotencyKey(
          "cap_" + UUID.randomUUID().toString().replace("-", ""));
    }
    return order.getCaptureIdempotencyKey();
  }

  /**
   * Per-refund PSP idempotency key (backlog #210, refining #65): derived
   * deterministically from the order id and the NEXT refund sequence
   * ({@code refundCount + 1}), then stored on the row as the latest
   * refund key. Deterministic derivation is the crash-safety mechanism:
   * {@code refundCount} only moves at the commit that records the
   * refund, so a retry after a crash between the PSP call and the commit
   * re-derives the SAME key and the mock replays instead of refunding
   * twice — while each committed refund advances the sequence, so the
   * next distinct refund's key is fresh and never reused for a different
   * amount. (Pre-#210 there was a single random key per order, which
   * cannot serve two distinct partial refunds: the second call would
   * have replayed the first refund's result.)
   */
  private String nextRefundKeyFor(Order order) {
    String key = "rfd_" + order.getId() + "_" + (order.getRefundCount() + 1);
    order.setRefundIdempotencyKey(key);
    return key;
  }

  private String validateKey(String key) {    if (key == null || key.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "Idempotency-Key must not be blank");
    }
    String trimmed = key.trim();
    if (trimmed.length() > MAX_KEY_LENGTH) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "Idempotency-Key too long (max 64 characters)");
    }
    return trimmed;
  }

  /**
   * Cancels an order: PENDING → CANCELLED. Rules:
   * <ul>
   *   <li>Only the order's buyer may cancel; anyone else gets 403. The check
   *       runs before anything else, mirroring {@link #pay(Long, Long)}, so
   *       an order id never leaks what the caller may do with it.</li>
   *   <li>Only PENDING orders can be cancelled. PAID orders → 422 ("cancel the
   *       mock payment instead" via {@link #refund(Long, boolean, Long)} —
   *       cancellation after capture is out of scope); terminal
   *       (COMPLETED/CANCELLED) orders → 422, except that re-cancelling an
   *       already-CANCELLED order is idempotent and simply returns the
   *       order.</li>
   *   <li>The listing flips RESERVED → AVAILABLE in the same transaction, so
   *       the list view offers the item again. Before this endpoint a PENDING
   *       order stranded the listing in RESERVED forever — there was no
   *       release path. The flip only runs when the item is actually
   *       RESERVED: a listing the seller already marked SOLD (or that is
   *       AVAILABLE from before order-creation reservations existed) is left
   *       alone. Once the order is terminal the
   *       {@code uq_order_active_item} guard releases, so the buyer may order
   *       the item again.</li>
   *   <li>The flip goes through {@link ItemRepository#save} (merge), the same
   *       path as {@link OrderCreationService#create}. The merge bumps
   *       {@code Item.@Version}, so a cancel-vs-pay race fails fast on the
   *       stale version: whichever of the two transactions commits second
   *       loses the order-row version check and gets 409 instead of both
   *       writing.</li>
   *   <li>Backlog #418: the cancel instant is stamped on
   *       {@code Order.cancelledAt} in the same transaction, so the
   *       cancellation is dated by its real transition, not by
   *       {@code updatedAt}.</li>
   * </ul>
   */
  @Transactional
  public OrderDto cancel(Long buyerId, Long orderId) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!order.getBuyerId().equals(buyerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "only the buyer can cancel this order");
    }
    if (order.getStatus() == OrderStatus.CANCELLED) {
      return OrderDto.from(order);
    }
    if (order.getStatus() == OrderStatus.PAID) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "order is PAID — cancel the mock payment instead via "
              + "POST /api/orders/{id}/refund");
    }
    if (order.getStatus() != OrderStatus.PENDING) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "order is " + order.getStatus() + ", cancellation is not allowed");
    }
    try {
      order.setStatus(OrderStatus.CANCELLED);
      // Backlog #418: stamp the real cancellation instant (the idempotent
      // re-cancel above returns before this point, so a replay never
      // rewrites it).
      order.setCancelledAt(clock().instant());
      Item item = items.findById(order.getItem().getId())
          .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
              "order points at a missing item"));
      if (item.getStatus() == ItemStatus.RESERVED) {
        item.setStatus(ItemStatus.AVAILABLE);
        items.save(item);
      }
      OrderDto dto = OrderDto.from(orders.save(order));
      // Flush deliberately inside the transaction (not at commit), mirroring
      // pay(): a concurrent transition of the order row between read and
      // write surfaces here as ObjectOptimisticLockingFailureException and is
      // mapped to 409. Without the flush the version check would happen at
      // commit, outside this try/catch, and the caller would see a 500.
      orders.flush();
      metrics().cancelled();
      // Backlog #122: audit after the flush, inside this transaction — a
      // version conflict (409) or any later rollback writes no row, and
      // the idempotent re-cancel above returns before this point.
      audit().record(buyerId, AuditAction.ORDER_CANCELLED, AuditTargetType.ORDER, orderId);
      // Backlog #157: notify the seller in the same transaction — the
      // idempotent re-cancel above returns before this point, so a
      // replay writes no duplicate row.
      notifications().record(order.getItem().getSellerId(),
          NotificationType.ORDER_CANCELLED, orderId);
      return dto;
    } catch (ObjectOptimisticLockingFailureException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "order was updated concurrently, please retry");
    }
  }

  /**
   * Cancels one stale PENDING order and releases its listing — the per-row
   * step of the stale-order expiry job (see
   * {@link PendingOrderExpiryService}). Rules:
   * <ul>
   *   <li>Only PENDING orders older than {@code cutoff} are touched. The
   *       status and age are re-checked inside this transaction: a
   *       concurrent pay/complete/cancel that committed after the job's
   *       worklist scan simply makes this method return {@code false},
   *       never double-transitions.</li>
   *   <li>The listing flips RESERVED → AVAILABLE in the same transaction, so
   *       the list view offers the item again. The flip only runs when the
   *       item is actually RESERVED: a listing the seller already marked
   *       SOLD by hand (PATCH /api/items/{id}/status) is left alone, while
   *       the order is still cancelled (it can no longer be completed).</li>
   *   <li>The flip goes through {@link ItemRepository#save} (merge), the
   *       same path as {@link #cancel(Long, Long)} and
   *       {@link OrderCreationService#create}. The merge bumps
   *       {@code Item.@Version}, and the in-transaction
   *       {@code orders.flush()} surfaces a concurrent order-row transition
   *       as {@code ObjectOptimisticLockingFailureException}, which the job
   *       catches per row and treats as "the concurrent transition won" —
   *       skipped, no retry, no crash loop.</li>
   * </ul>
   *
   * <p>Deliberately NO audit row (backlog #122): expiry is a system
   * transition with no actor, and stamping the buyer as the actor of an
   * {@code ORDER_CANCELLED} row would falsify the trail. Buyer cancels via
   * {@link #cancel(Long, Long)} are audited; expiries are not.
   *
   * @return {@code true} when the order was expired by this call,
   *         {@code false} when it was already non-PENDING or not stale.
   */
  @Transactional
  public boolean expireStaleOrder(Long orderId, Instant cutoff) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new IllegalStateException(
            "order " + orderId + " vanished from the expiry worklist"));
    if (order.getStatus() != OrderStatus.PENDING || !order.getCreatedAt().isBefore(cutoff)) {
      return false;
    }
    order.setStatus(OrderStatus.CANCELLED);
    // Backlog #418: an expiry is a cancellation too — stamp the same
    // cancelledAt the buyer path stamps, so a CANCELLED row always
    // carries its transition instant whichever path cancelled it.
    order.setCancelledAt(clock().instant());
    Item item = items.findById(order.getItem().getId())
        .orElseThrow(() -> new IllegalStateException(
            "order " + orderId + " points at a missing item"));
    if (item.getStatus() == ItemStatus.RESERVED) {
      item.setStatus(ItemStatus.AVAILABLE);
      items.save(item);
    }
    orders.save(order);
    // Flush deliberately inside the transaction (not at commit), mirroring
    // pay()/cancel(): a concurrent transition of the order row between read
    // and write surfaces here as ObjectOptimisticLockingFailureException.
    // Without the flush the version check would happen at commit, outside
    // the job's per-row try/catch, and the batch would die on the first
    // race instead of skipping the row.
    orders.flush();
    metrics().expired();
    // Backlog #157: expiry writes no audit row (no actor — see above),
    // but the buyer is still notified in this transaction: they are the
    // one party who needs to learn their order lapsed.
    notifications().record(order.getBuyerId(), NotificationType.ORDER_EXPIRED, orderId);
    return true;
  }

  /**
   * Captures payment for an order (mock PSP — no real money moves) and
   * transitions it PENDING → PAID. Rules:
   * <ul>
   *   <li>Only the order's buyer may pay; anyone else gets 403. The check
   *       runs before anything else so an order id never leaks whether the
   *       caller could have paid.</li>
   *   <li>Paying an already-PAID order is idempotent: it returns the order
   *       without a second capture (no double-charge).</li>
   *   <li>Terminal orders (COMPLETED/CANCELLED/REFUNDED) cannot be paid
   *       → 422; a DISPUTED order is frozen pending its ADMIN resolution
   *       (backlog #169) and likewise answers 422.</li>
   *   <li>The listing flips AVAILABLE → RESERVED in the same transaction, so
   *       the list view stops offering an item that has just been paid for.
   *       (Since order creation now reserves the listing, this is usually a
   *       no-op; it still enforces the invariant for orders created before
   *       that change.)</li>
   *   <li>A concurrent modification of the order row between read and write
   *       surfaces as {@code ObjectOptimisticLockingFailureException} from
   *       the {@code @Version} field and is mapped to 409, fail-fast.
   *       The capture carries an order-scoped idempotency key (see
   *       {@link #captureKeyFor(Order)}): on a pay race the losing thread
   *       still calls {@link PaymentService#capture} before its version
   *       check fails at flush, but the key is per-order, so the loser's
   *       pre-flush call replays the winner's already-stored capture
   *       result instead of issuing a second logical capture — the mock is
   *       side-effect-free either way, and a real PSP would apply the same
   *       replay. Backlog #65 closed the declared follow-up.</li>
   *   <li>A declined capture (backlog #92 — the buyer passes the mock's
   *       documented {@code tok_decline} test token) surfaces as
   *       {@code PaymentDeclinedException} → 402 in the envelope. The
   *       exception rolls this transaction back, so the order stays
   *       PENDING, the listing stays RESERVED, and the capture key the
   *       PSP seam declined under is neither remembered by the mock nor
   *       persisted on the row — a retry with a succeeding token captures
   *       normally. The decline itself is counted on
   *       {@code payments.declined} (#115, see {@link OrderMetrics}).</li>
   *   <li>Backlog #211: every capture attempt is written to the durable
   *       payment-attempt ledger ({@link PaymentAttemptRecorder}) — a
   *       SUCCEEDED row joins this transaction (recorded after the
   *       flush, so a rolled-back pay leaves none), a DECLINED row is
   *       recorded through the recorder's REQUIRES_NEW transaction in
   *       the decline catch so it survives the rollback. The payment
   *       token itself is never stored, in any column.</li>
   *   <li>Backlog #179: a successful capture also mints the buyer's
   *       6-digit handover code in this transaction — only its SHA-256
   *       hash is stored, and the plaintext is returned in this pay
   *       response only (see {@link #mintHandoverCode}).</li>
   * </ul>
   */
  @Transactional
  public OrderDto pay(Long buyerId, Long orderId) {
    return pay(buyerId, orderId, null);
  }

  /**
   * {@link #pay(Long, Long)} with an explicit mock payment token (see
   * {@link PayRequest}); {@code null} uses the mock's default succeeding
   * token.
   */
  @Transactional
  public OrderDto pay(Long buyerId, Long orderId, String paymentToken) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!order.getBuyerId().equals(buyerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "only the buyer can pay for this order");
    }
    if (order.getStatus() == OrderStatus.PAID) {
      // Backlog #153: an idempotent re-pay records no timer sample,
      // exactly as it moves no orders.paid counter — see OrderMetrics.
      // The 404/403/422 rejections above and here likewise record no
      // sample: the pay timer starts at the capture attempt below.
      return OrderDto.from(order);
    }
    if (order.getStatus() == OrderStatus.COMPLETED
        || order.getStatus() == OrderStatus.CANCELLED
        || order.getStatus() == OrderStatus.REFUNDED
        || order.getStatus() == OrderStatus.DISPUTED) {
      // DISPUTED is frozen pending its ADMIN resolution (backlog #169 —
      // no transition may race a resolution); REFUNDED joins the same
      // terminal guard — before #169 it fell through to a fresh capture.
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "order is " + order.getStatus() + ", payment is not allowed");
    }
    // Backlog #153: one orders.pay.duration sample per capture attempt.
    Timer.Sample sample = metrics().startPayTimer();
    boolean timerStopped = false;
    // Backlog #211: the capture key is declared outside the try so the
    // decline catch below can record the attempt under the very key the
    // PSP seam declined — the key is generated before the capture call.
    String captureKey = null;
    try {
      // Backlog #114: persist the PSP capture reference in the same
      // transaction as the transition, so a paid order always names the
      // reference it would be reconciled by. A declined capture throws
      // before this assignment (and rolls the transaction back), so it
      // stores nothing; an idempotent re-pay returned above, before any
      // fresh capture, so the stored id is never replaced.
      captureKey = captureKeyFor(order);
      PaymentService.CaptureResult capture =
          payments.capture(order, captureKey, paymentToken);
      order.setCaptureId(capture.captureId());
      order.setStatus(OrderStatus.PAID);
      // Backlog #180: stamp the real payment instant for the receipt and
      // the dispute window (#418) — orders previously carried no paidAt,
      // so both had to approximate from updatedAt.
      order.setPaidAt(clock().instant());
      order.getItem().setStatus(ItemStatus.RESERVED);
      // Backlog #179: mint the buyer's handover code in the same
      // transaction as the transition — only its hash is stored, and
      // the plaintext leaves in THIS response, its one disclosure (a
      // declined capture threw above, so it mints nothing; the
      // idempotent re-pay returned earlier, so it never re-mints).
      String handoverCode = mintHandoverCode(order);
      OrderDto dto = OrderDto.from(orders.save(order), handoverCode);
      // Flush deliberately inside the transaction (not at commit): the
      // UPDATE runs now, so a concurrent modification of the order row
      // between read and write surfaces here as
      // ObjectOptimisticLockingFailureException and is mapped to 409.
      // Without the flush the version check would happen at commit, outside
      // this try/catch, and the caller would see a 500 instead.
      orders.flush();
      // Backlog #211: exactly one SUCCEEDED attempt row, written here —
      // after the flush, inside this transaction (the recorder joins
      // it), so a pay that still rolls back leaves no success row, and
      // the idempotent re-pay above returned before any recording. The
      // payment token is never passed to the recorder.
      if (paymentAttempts() != null) {
        paymentAttempts().recordSucceeded(orderId, captureKey);
      }
      // Backlog #124: the capture id is now durable on the flushed row,
      // so the mock PSP's replay entry for this key has done its job —
      // forget it instead of leaking one map entry per paid order for
      // the process lifetime. Placement AFTER the flush is the safety
      // property: a 409 race loser throws at its own flush above and
      // never reaches this line, so it cannot forget the winner's entry
      // while the winner may still need to replay it; the winner forgets
      // only its own key, and forgetting is keyed/idempotent.
      payments.forgetCapture(captureKey);
      metrics().paid();
      metrics().stopPayTimer(sample, true);
      timerStopped = true;
      // Backlog #122: audit after the flush, inside this transaction — a
      // version conflict (409) or any later rollback writes no row, the
      // idempotent re-pay above returns before this point, and a declined
      // capture throws before reaching it (and rolls back besides).
      audit().record(buyerId, AuditAction.ORDER_PAID, AuditTargetType.ORDER, orderId);
      // Backlog #157: notify the seller in the same transaction — the
      // idempotent re-pay above returns before this point, so a replay
      // writes no duplicate row.
      notifications().record(order.getItem().getSellerId(),
          NotificationType.ORDER_PAID, orderId);
      return dto;
    } catch (PaymentDeclinedException e) {
      if (!timerStopped) {
        metrics().stopPayTimer(sample, false);
      }
      // Backlog #115: count the decline at exactly this point. The
      // exception rolls the transaction back (order stays PENDING), but
      // a Micrometer counter is not transactional — the increment
      // survives the rollback, which is the point: the decline happened
      // even though no state transition did. A 409 race loss lands in
      // the catch below and is never counted as a decline.
      metrics().paymentsDeclined();
      // Backlog #211: the DECLINED attempt row is written through the
      // recorder's REQUIRES_NEW transaction BEFORE the rethrow, so it
      // commits on its own and survives this transaction's rollback —
      // the durable counterpart of the non-transactional counter above.
      // Only the order id and the PSP idempotency key are recorded; the
      // payment token is never stored anywhere.
      if (paymentAttempts() != null) {
        paymentAttempts().recordDeclined(orderId, captureKey);
      }
      throw e;
    } catch (ObjectOptimisticLockingFailureException e) {
      if (!timerStopped) {
        metrics().stopPayTimer(sample, false);
      }
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "order was updated concurrently, please retry");
    } catch (RuntimeException e) {
      // Any other failure inside the capture attempt still records its
      // one failure sample (#153) before propagating unchanged.
      if (!timerStopped) {
        metrics().stopPayTimer(sample, false);
      }
      throw e;
    }
  }

  /**
   * Marks an order COMPLETED: the seller confirms the handoff after the
   * buyer paid. Rules:
   * <ul>
   *   <li>Only the listing's seller (or an ADMIN) may complete; the buyer
   *       and anyone else gets 403. The check runs before anything else,
   *       mirroring {@link #pay(Long, Long)}, so an order id never leaks
   *       whether the caller could have paid for it.</li>
   *   <li>Only PAID orders can be completed. PENDING/CANCELLED orders →
   *       422; a re-complete of an already-COMPLETED order is idempotent and
   *       simply returns the order (no code is demanded for the replay —
   *       the transition already happened). Backlog #222: a SHIPPED order
   *       is likewise 422 here — the shipped path completes only via the
   *       buyer's receipt confirmation ({@link #confirmReceipt}), so the
   *       two completion paths are mutually exclusive.</li>
   *   <li>Backlog #179: a SELLER completion must present the buyer's
   *       6-digit handover code (minted at pay time, hash-only on the
   *       row). Missing and wrong codes are the identical 400 — no
   *       oracle distinguishes them — and each failure is counted
   *       durably ({@link HandoverAttemptService}); after
   *       {@code app.orders.handover.max-attempts} consecutive failures
   *       the code locks for {@code app.orders.handover.lock-duration}
   *       and even the correct code gets the same 400 until it expires.
   *       The lock gates only this exchange — never the buyer's dispute
   *       path. Backlog #234: the code itself also expires
   *       ({@code app.orders.handover.ttl}, default 7 days after
   *       minting) — an expired code answers 422 naming the regenerate
   *       endpoint, without feeding the failure counter, and codes
   *       minted before #234 (null expiry) are grandfathered rather
   *       than stranded. An ADMIN caller needs no code: that completion
   *       is an explicit override and is audited as
   *       {@code ORDER_COMPLETED_ADMIN_OVERRIDE}, never as a
   *       code-verified {@code ORDER_COMPLETED}.</li>
   *   <li>The listing flips RESERVED → SOLD in the same transaction, so the
   *       list view stops offering a paid-for item. Without this endpoint a
   *       PAID order stranded its listing in RESERVED forever — the mirror
   *       image of the PENDING strand bug {@link #cancel(Long, Long)}
   *       fixed. The flip only runs when the item is actually RESERVED: a
   *       listing the seller already marked SOLD by hand (PATCH
   *       /api/items/{id}/status) is left alone.</li>
   *   <li>The flip goes through {@link ItemRepository#save} (merge), the same
   *       path as {@link #cancel(Long, Long)} and
   *       {@link OrderCreationService#create}. The merge bumps
   *       {@code Item.@Version}, and the in-transaction
   *       {@code orders.flush()} surfaces a concurrent order-row transition
   *       as {@code ObjectOptimisticLockingFailureException}, mapped to 409
   *       fail-fast.</li>
   * </ul>
   */
  @Transactional
  public OrderDto complete(Long callerId, boolean callerIsAdmin, Long orderId,
                           String handoverCode) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!callerIsAdmin && !order.getItem().getSellerId().equals(callerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "only the seller can complete this order");
    }
    if (order.getStatus() == OrderStatus.COMPLETED) {
      return OrderDto.from(order);
    }
    if (order.getStatus() != OrderStatus.PAID) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "order is " + order.getStatus() + ", completion is not allowed");
    }
    if (!callerIsAdmin) {
      verifyHandoverCode(order, handoverCode);
    }
    OrderDto dto = transitionToCompleted(order, callerId,
        callerIsAdmin ? AuditAction.ORDER_COMPLETED_ADMIN_OVERRIDE
            : AuditAction.ORDER_COMPLETED);
    if (!callerIsAdmin) {
      // Backlog #348: the handover code was presented and verified
      // above, and the transition just succeeded — this completion is
      // a handover confirmation. The ADMIN override (no code) and the
      // shipped-path receipt confirmation (confirmReceipt calls
      // transitionToCompleted directly) never reach this line, and
      // the idempotent re-complete above returns before it.
      metrics().handoverConfirmed();
    }
    return dto;
  }

  /**
   * Ships a PAID order (backlog #222): the mailed-sale path, chosen by
   * the seller instead of the in-person handover. Rules:
   * <ul>
   *   <li>Only the listing's seller (or an ADMIN) may ship; the buyer
   *       and anyone else gets 403. The check runs before anything else,
   *       mirroring {@link #complete}, so an order id never leaks
   *       whether the caller could have shipped it.</li>
   *   <li>Only PAID orders ship. PENDING/CANCELLED/COMPLETED/SHIPPED
   *       orders → 422 — in particular, shipping a handover-completed
   *       order is 422, and re-shipping an already-SHIPPED order is
   *       422 (a second carrier/tracking pair would silently overwrite
   *       the first; the seller ships once).</li>
   *   <li>Carrier and tracking number are seller-entered free text,
   *       trimmed and stored verbatim: blank values are rejected 400
   *       (the controller's jakarta validation normally fires first;
   *       this guard covers direct service calls), and the column caps
   *       (64 / 128 chars) are enforced by the same validation.</li>
   *   <li>The listing stays RESERVED while shipped — it flips to SOLD
   *       only when the buyer confirms receipt ({@link #confirmReceipt}).
   *       The order stays in the active set (see {@link OrderStatus}),
   *       so no second order can be created on the listing meanwhile.
   *       The in-transaction flush surfaces a concurrent transition as
   *       409, mirroring {@link #complete}.</li>
   *   <li>No carrier API is called and no delivery status is tracked:
   *       the buyer sees the carrier + tracking number on their order
   *       view and confirms receipt by hand. A SHIPPED order can still
   *       be disputed inside the #169 window (see
   *       {@code DisputeService}).</li>
   *   <li>Backlog #238: the buyer is notified in the same transaction
   *       ({@code ORDER_SHIPPED}, mutable per #216) — the tracking
   *       number is only useful if the buyer learns the parcel exists.
   *       The 422 re-ship above returns before this point, so a
   *       rejected re-ship writes no second row; the shipper is never
   *       the recipient, whether seller or ADMIN.</li>
   * </ul>
   */
  @Transactional
  public OrderDto ship(Long callerId, boolean callerIsAdmin, Long orderId,
                       String carrier, String trackingNumber) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!callerIsAdmin && !order.getItem().getSellerId().equals(callerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "only the seller can ship this order");
    }
    if (order.getStatus() != OrderStatus.PAID) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "order is " + order.getStatus() + ", shipping is not allowed");
    }
    if (carrier == null || carrier.isBlank()
        || trackingNumber == null || trackingNumber.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "carrier and tracking number are required");
    }
    try {
      order.setStatus(OrderStatus.SHIPPED);
      order.setCarrier(carrier.trim());
      order.setTrackingNumber(trackingNumber.trim());
      order.setShippedAt(clock().instant());
      OrderDto dto = OrderDto.from(orders.save(order));
      orders.flush();
      // Backlog #348: counted after the flush, mirroring
      // transitionToCompleted — a lost @Version race (409) or any
      // later rollback moves no counter.
      metrics().shipped();
      audit().record(callerId, AuditAction.ORDER_SHIPPED,
          AuditTargetType.ORDER, orderId);
      // Backlog #238: notify the buyer in the same transaction — a
      // rollback writes no row, and the 422 re-ship above returns
      // before this point, so a rejected re-ship notifies nobody.
      notifications().record(order.getBuyerId(),
          NotificationType.ORDER_SHIPPED, orderId);
      return dto;
    } catch (ObjectOptimisticLockingFailureException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "order was updated concurrently, please retry");
    }
  }

  /**
   * Confirms receipt of a SHIPPED order (backlog #222): the buyer closes
   * the mailed-sale path. Rules:
   * <ul>
   *   <li>Only the order's buyer may confirm (403 otherwise, mirroring
   *       {@link #pay(Long, Long)}); the seller cannot confirm their own
   *       shipment, and an ADMIN cannot either — receipt is the buyer's
   *       statement that the parcel arrived.</li>
   *   <li>Only SHIPPED orders confirm. PAID orders → 422 (nothing has
   *       shipped yet); a re-confirm of an already-COMPLETED order is
   *       idempotent and returns the order, mirroring
   *       {@link #complete}'s re-complete.</li>
   *   <li>The completion side effects are exactly {@link #complete}'s —
   *       RESERVED → SOLD flip, {@code completedAt} stamp, #221
   *       settlement row, audit and buyer notification — because both
   *       paths end in the same COMPLETED state; only the audit action
   *       differs ({@code ORDER_RECEIPT_CONFIRMED}), so the trail shows
   *       which path an order took. The handover attempt counter is
   *       cleared as part of the shared transition (a shipped order
   *       never used the code, so there is nothing to preserve).</li>
   * </ul>
   */
  @Transactional
  public OrderDto confirmReceipt(Long buyerId, Long orderId) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!order.getBuyerId().equals(buyerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "only the buyer can confirm receipt of this order");
    }
    if (order.getStatus() == OrderStatus.COMPLETED) {
      return OrderDto.from(order);
    }
    if (order.getStatus() != OrderStatus.SHIPPED) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "order is " + order.getStatus() + ", receipt confirmation is not allowed");
    }
    return transitionToCompleted(order, buyerId, AuditAction.ORDER_RECEIPT_CONFIRMED);
  }

  /**
   * Shared COMPLETED transition for {@link #complete} and
   * {@link #confirmReceipt} (backlog #222): the two paths must never
   * drift apart on the settlement row, the listing flip, or the audit
   * trail. Callers own the authorization and state gates above; this
   * method owns only the transition itself. The audit action is the
   * caller's: {@code ORDER_COMPLETED} / {@code ORDER_COMPLETED_ADMIN_OVERRIDE}
   * for the handover path, {@code ORDER_RECEIPT_CONFIRMED} for the
   * shipped path.
   */
  private OrderDto transitionToCompleted(Order order, Long actorId, AuditAction action) {
    try {
      order.setStatus(OrderStatus.COMPLETED);
      // Backlog #180: stamp the real completion instant for the receipt.
      order.setCompletedAt(clock().instant());
      // Backlog #179: a successful completion clears the handover
      // attempt counter and any (expired) lock in the same transaction.
      order.setHandoverFailedAttempts(0);
      order.setHandoverLockedUntil(null);
      Item item = items.findById(order.getItem().getId())
          .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
              "order points at a missing item"));
      if (item.getStatus() == ItemStatus.RESERVED) {
        item.setStatus(ItemStatus.SOLD);
        items.save(item);
      }
      OrderDto dto = OrderDto.from(orders.save(order));
      // Flush deliberately inside the transaction (not at commit), mirroring
      // pay()/cancel(): a concurrent transition of the order row between read
      // and write surfaces here as ObjectOptimisticLockingFailureException
      // and is mapped to 409. Without the flush the version check would
      // happen at commit, outside this try/catch, and the caller would see a
      // 500.
      orders.flush();
      metrics().completed();
      // Backlog #221: the settlement row is created in this same
      // transaction — a completion that rolls back leaves no payout
      // behind, and a re-complete returns before this point, so the
      // row is created exactly once. Direct unit tests construct this
      // service without a payout bean; they skip creation (null guard).
      if (payouts != null) {
        payouts.createForCompletedOrder(order);
      }
      // Backlog #98: audit after the flush, inside this transaction — a
      // version conflict (409) or any later rollback writes no row, and
      // the idempotent re-complete above returns before this point.
      audit().record(actorId, action, AuditTargetType.ORDER, order.getId());
      // Backlog #157: notify the buyer in the same transaction — the
      // idempotent re-complete above returns before this point. For the
      // receipt path the buyer is the actor, so this is a completion
      // notice for an action they just took, kept for symmetry with the
      // handover path rather than a second, path-specific type.
      notifications().record(order.getBuyerId(),
          NotificationType.ORDER_COMPLETED, order.getId());
      return dto;
    } catch (ObjectOptimisticLockingFailureException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "order was updated concurrently, please retry");
    }
  }

  /**
   * Verifies a seller-presented handover code against the order's stored
   * hash (backlog #179). Every failure — missing code, wrong code, an
   * order whose code was never minted, a code under an active lock — is
   * the identical 400 with the identical message, so the exchange leaks
   * nothing about which case fired. Genuine guesses (a code was
   * presented and did not match, or none was) feed the durable counter
   * via {@link #recordHandoverFailure} BEFORE the throw, in that
   * service's own transaction; a locked code refuses without counting
   * (the lock is already engaged). The comparison is constant-time
   * ({@link MessageDigest#isEqual} over the two hashes).
   *
   * <p>Backlog #234 exception to the identical-400 rule: an EXPIRED
   * code is a state the seller can act on, not a guess to hide, so it
   * answers 422 naming the regenerate endpoint — and it is checked
   * before the hash comparison, after the lock check, and without
   * feeding the failure counter. A null expiry is a pre-#234 code and
   * is grandfathered (never expires by time). The boundary is
   * inclusive: at exactly the expiry instant the code is already dead.
   */
  private void verifyHandoverCode(Order order, String handoverCode) {
    Instant now = clock().instant();
    Instant lockedUntil = order.getHandoverLockedUntil();
    if (lockedUntil != null && now.isBefore(lockedUntil)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "invalid handover code");
    }
    Instant expiresAt = order.getHandoverCodeExpiresAt();
    if (expiresAt != null && !now.isBefore(expiresAt)) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "handover code expired — ask the buyer to regenerate it via "
              + "POST /api/orders/{id}/handover-code/regenerate");
    }
    boolean matches = handoverCode != null && !handoverCode.isBlank()
        && order.getHandoverCodeHash() != null
        && MessageDigest.isEqual(
            handoverHash(handoverCode.trim()).getBytes(StandardCharsets.UTF_8),
            order.getHandoverCodeHash().getBytes(StandardCharsets.UTF_8));
    if (!matches) {
      recordHandoverFailure(order.getId());
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "invalid handover code");
    }
  }

  /**
   * Regenerates the buyer's handover code (backlog #179): mints a fresh
   * code, replacing the stored hash — the old code is invalid from this
   * commit on — and returns the new plaintext in this response, its one
   * disclosure. This is the recovery path for a buyer who lost the code
   * from the pay response (the hash-only store makes the old one
   * unrecoverable by design), and the minting path for orders paid
   * before #179 landed. Buyer-only (403 otherwise, mirroring
   * {@link #pay(Long, Long)}); only a PAID order carries a live code —
   * anything else is 422. Regeneration also clears the failed-attempt
   * counter and any lock: the buyer must never be locked out of
   * receiving their own item by a seller-side guessing streak.
   * Backlog #234: regeneration restamps the expiry (now + ttl), so a
   * code regenerated after expiry carries a fresh lifetime — it is
   * the recovery path for an expired code, not just a lost one.
   * Backlog #438: a regeneration that actually rotates the code writes
   * a {@code HANDOVER_CODE_REGENERATED} audit row (actor = the buyer,
   * target = the order) in the same transaction; refused calls and a
   * coincidentally identical re-mint write none.
   */
  @Transactional
  public OrderDto regenerateHandoverCode(Long buyerId, Long orderId) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!order.getBuyerId().equals(buyerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "only the buyer can regenerate the handover code for this order");
    }
    if (order.getStatus() != OrderStatus.PAID) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "order is " + order.getStatus() + ", a handover code can only be "
              + "regenerated while the order is PAID");
    }
    String previousHash = order.getHandoverCodeHash();
    String code = mintHandoverCode(order);
    OrderDto dto = OrderDto.from(orders.save(order), code);
    orders.flush();
    // Backlog #438: audit after the flush, inside this transaction — a
    // rolled-back regeneration leaves no row. A mint that coincidentally
    // re-issues the identical code rotated nothing, so it writes none.
    if (!handoverHash(code).equals(previousHash)) {
      audit().record(buyerId, AuditAction.HANDOVER_CODE_REGENERATED,
          AuditTargetType.ORDER, orderId);
    }
    return dto;
  }

  /**
   * Refunds a captured order (mock PSP — see {@link PaymentService}):
   * full refunds transition PAID → REFUNDED; partial refunds
   * (backlog #210) move money while the order stays PAID. Rules:
   * <ul>
   *   <li>Only the listing's seller (or an ADMIN) may refund; the buyer and
   *       anyone else gets 403. This is a deliberate design decision: the
   *       buyer cannot self-refund after capture — capture settles money
   *       with the seller, so releasing the refund is the seller's (or a
   *       platform admin's) call. The check runs before anything else,
   *       mirroring {@link #pay(Long, Long)}, so an order id never leaks
   *       whether the caller could have acted on it.</li>
   *   <li>Only PAID orders can be refunded. PENDING/CANCELLED/COMPLETED
   *       orders → 422; a re-refund of an already-REFUNDED order is
   *       idempotent and simply returns the order without calling the PSP
   *       seam again (the mock counts refund calls — see
   *       {@link PaymentService#refundsIssued()} — and tests pin the
   *       single-invocation guarantee for the full-refund path).</li>
   *   <li>Amount (backlog #210): {@code amountCents == null} refunds
   *       everything still refundable — exactly the pre-#210 behaviour.
   *       A present amount is validated BEFORE any PSP call: non-positive
   *       or more than the remaining balance
   *       ({@code amountCents - refundedAmountCents}) → 422 with zero PSP
   *       calls. Each accepted refund adds to the cumulative
   *       {@code refundedAmountCents}; the order stays PAID while the
   *       cumulative total is below the order amount and flips to
   *       REFUNDED exactly when it reaches it — and only that flip
   *       releases the listing (next rule) and counts the
   *       {@code orders.refunded} transition metric.</li>
   *   <li>Reason (backlog #239): a reason is required on every direct
   *       refund call (blank → 400, over 500 chars → 400), validated
   *       before the idempotent re-refund return, and stored on a
   *       REFUNDED payment-attempt row in the same transaction — the
   *       row the ADMIN attempt viewer and the order receipt surface.
   *       Dispute-resolved refunds do not write this row; their note
   *       is backlog #240.</li>
   *   <li>On the completing flip the listing goes RESERVED → AVAILABLE
   *       in the same transaction, so the list view offers the refunded
   *       item again. The flip only runs when the item is actually
   *       RESERVED: a listing the seller already marked SOLD by hand
   *       (PATCH /api/items/{id}/status) is left alone. A partial refund
   *       never touches the listing — the sale is still live.</li>
   *   <li>The flip goes through {@link ItemRepository#save} (merge), the
   *       same path as {@link #cancel(Long, Long)}. The merge bumps
   *       {@code Item.@Version}, and the in-transaction
   *       {@code orders.flush()} surfaces a concurrent order-row
   *       transition as {@code ObjectOptimisticLockingFailureException},
   *       mapped to 409 fail-fast — so two concurrent partial refunds
   *       can never push the cumulative total past the order amount:
   *       the loser either sees the winner's committed balance (and its
   *       amount is re-validated against the smaller remainder) or
   *       loses the version race → 409. Each refund carries its own
   *       order-scoped idempotency key derived from the refund sequence
   *       (see {@link #nextRefundKeyFor(Order)}).</li>
   * </ul>
   */
  /**
   * Refund with a required reason (backlog #239) — see
   * {@link #refund(Long, boolean, Long, Long, String)}. The older
   * no-reason overloads are gone on purpose: a service-level caller
   * must not be able to move money back without saying why, any more
   * than the HTTP endpoint can.
   */
  @Transactional
  public OrderDto refund(Long callerId, boolean callerIsAdmin, Long orderId,
                         Long amountCents, String reason) {
    Order order = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "order not found"));
    if (!callerIsAdmin && !order.getItem().getSellerId().equals(callerId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,
          "only the seller can refund this order");
    }
    // Backlog #239: reason validation runs before the idempotent
    // re-refund return — a request without a reason is malformed even
    // when the money has already moved, and silently returning the
    // order would hide that. The trimmed reason is what gets stored.
    String trimmedReason = reason == null ? null : reason.strip();
    if (trimmedReason == null || trimmedReason.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "refund reason is required");
    }
    if (trimmedReason.length() > 500) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "refund reason must be at most 500 characters");
    }
    if (order.getStatus() == OrderStatus.REFUNDED) {
      return OrderDto.from(order);
    }
    if (order.getStatus() != OrderStatus.PAID) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "order is " + order.getStatus() + ", refund is not allowed");
    }
    long remaining = order.getAmountCents() - order.getRefundedAmountCents();
    long amount = amountCents == null ? remaining : amountCents;
    if (amount <= 0) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "refund amount must be positive");
    }
    if (amount > remaining) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "refund amount exceeds the remaining refundable amount");
    }
    boolean completesRefund = amount == remaining;
    // Backlog #404: one orders.refund.duration sample per refund attempt.
    Timer.Sample sample = metrics().startRefundTimer();
    boolean timerStopped = false;
    try {
      String refundKey = nextRefundKeyFor(order);
      PaymentService.RefundResult refund =
          payments.refund(order, refundKey, amount);
      // Backlog #114/#210: persist the LATEST PSP refund reference in the
      // same transaction as the money movement; the cumulative total and
      // the sequence advance with it. An idempotent re-refund of a fully
      // refunded order returned above, before any fresh refund call, so
      // a completed refund's stored state is never rewritten.
      order.setRefundId(refund.refundId());
      order.setRefundedAmountCents(order.getRefundedAmountCents() + amount);
      order.setRefundCount(order.getRefundCount() + 1);
      // Backlog #418: stamp the refund instant on every accepted refund —
      // a partial refund moves money and deserves its timestamp, and the
      // completing refund re-stamps it, so this is the most recent refund.
      // An idempotent re-refund returned above, before any fresh refund
      // call, so a replay never rewrites it.
      order.setRefundedAt(clock().instant());
      if (completesRefund) {
        order.setStatus(OrderStatus.REFUNDED);
        Item item = items.findById(order.getItem().getId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "order points at a missing item"));
        if (item.getStatus() == ItemStatus.RESERVED) {
          item.setStatus(ItemStatus.AVAILABLE);
          items.save(item);
        }
      }
      OrderDto dto = OrderDto.from(orders.save(order));
      // Flush deliberately inside the transaction (not at commit), mirroring
      // pay()/cancel()/complete(): a concurrent transition of the order row
      // between read and write surfaces here as
      // ObjectOptimisticLockingFailureException and is mapped to 409.
      // Without the flush the version check would happen at commit, outside
      // this try/catch, and the caller would see a 500 instead.
      orders.flush();
      // Backlog #124: the refund id is durable on the flushed row, so drop
      // the PSP replay entry; a 409 race loser threw at the flush above
      // and never reaches this line, so it cannot forget the winner's entry.
      payments.forgetRefund(refundKey);
      // Backlog #239: one REFUNDED payment-attempt row per accepted
      // refund, in this same transaction (so a later rollback erases
      // it) and after the flush (so a 409 loser records nothing).
      // The row is what the ADMIN attempt viewer and the receipt read.
      paymentAttempts().recordRefunded(orderId, refundKey, trimmedReason);
      if (completesRefund) {
        metrics().refunded();
      }
      // Backlog #404: the attempt succeeded (a partial refund counts
      // here too — money moved — even though orders.refunded only
      // moves on the completing flip above). Stopped before the audit
      // and notification writes below, mirroring pay(): a later
      // side-effect failure must not re-tag the attempt.
      metrics().stopRefundTimer(sample, true);
      timerStopped = true;
      // Backlog #98: audit after the flush, inside this transaction — a
      // version conflict (409) or any later rollback writes no row, and
      // the idempotent re-refund above returns before this point. A
      // partial refund is audited too: money moved, even though the
      // order did not transition.
      audit().record(callerId, AuditAction.ORDER_REFUNDED, AuditTargetType.ORDER, orderId);
      // Backlog #157: notify the buyer in the same transaction — the
      // idempotent re-refund above returns before this point.
      notifications().record(order.getBuyerId(),
          NotificationType.ORDER_REFUNDED, orderId);
      return dto;
    } catch (ObjectOptimisticLockingFailureException e) {
      if (!timerStopped) {
        metrics().stopRefundTimer(sample, false);
      }
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "order was updated concurrently, please retry");
    } catch (RuntimeException e) {
      // Any other failure inside the refund attempt still records its
      // one failure sample (#404) before propagating unchanged.
      if (!timerStopped) {
        metrics().stopRefundTimer(sample, false);
      }
      throw e;
    }
  }
}
