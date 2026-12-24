package com.toni.marketplace.item;

import java.io.IOException;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ItemService {

  private static final Logger log = LoggerFactory.getLogger(ItemService.class);

  private final ItemRepository items;
  private final CategoryRepository categories;
  private final ItemPhotoRepository itemPhotos;
  private final ItemMapper mapper;
  private final ImageStorageService imageStorage;
  private final DataSource dataSource;
  private final ListingExpiryProperties listingProps;
  private final Clock clock;
  private final com.toni.marketplace.auth.UserBlockRepository blocks;
  private final com.toni.marketplace.auth.SellerFollowRepository follows;
  private final FavoriteRepository favorites;
  private final com.toni.marketplace.notification.NotificationService notifications;
  private final RecentlyViewedService recentlyViewed;
  private final ItemPriceHistoryRepository priceHistory;

  /** Maximum gallery photos per listing (backlog #69). */
  static final int MAX_PHOTOS = 6;

  /** Maximum similar listings on the detail rail (backlog #202). */
  static final int SIMILAR_LIMIT = 6;

  /** Maximum rows on the search-suggestion dropdown (backlog #235). */
  static final int SUGGESTION_LIMIT = 8;

  /**
   * Lazily probed once: whether the connected database is MySQL (see
   * {@link #isMySql()}). Volatile so concurrent first requests see the same
   * answer without re-probing the pool.
   */
  private volatile Boolean mySqlDatabase;

  public ItemService(ItemRepository items, CategoryRepository categories,
                     ItemPhotoRepository itemPhotos, ItemMapper mapper,
                     ImageStorageService imageStorage, DataSource dataSource,
                     ListingExpiryProperties listingProps, Clock clock,
                     com.toni.marketplace.auth.UserBlockRepository blocks,
                     com.toni.marketplace.auth.SellerFollowRepository follows,
                     FavoriteRepository favorites,
                     com.toni.marketplace.notification.NotificationService notifications,
                     RecentlyViewedService recentlyViewed,
                     ItemPriceHistoryRepository priceHistory) {
    this.items = items;
    this.categories = categories;
    this.itemPhotos = itemPhotos;
    this.mapper = mapper;
    this.imageStorage = imageStorage;
    this.dataSource = dataSource;
    this.listingProps = listingProps;
    this.clock = clock;
    this.blocks = blocks;
    this.follows = follows;
    this.favorites = favorites;
    this.notifications = notifications;
    this.recentlyViewed = recentlyViewed;
    this.priceHistory = priceHistory;
  }

  /**
   * The sellers {@code callerId} has blocked (backlog #187), as the
   * browse exclusion set. Null-safe by design: internal callers (the
   * saved-search matcher, the data export, direct unit tests built
   * without the block store) pass no caller and exclude nobody.
   */
  private List<Long> blockedSellerIds(Long callerId) {
    if (callerId == null || blocks == null) {
      return List.of();
    }
    List<Long> ids = blocks.findBlockedIdsByBlockerId(callerId);
    return ids != null ? ids : List.of();
  }

  /**
   * The highest listing id currently in the table (0 when empty).
   * The saved-search matcher (backlog #182) baselines a search's
   * watermark at this value so only listings created afterwards can
   * ever match as "new".
   */
  @Transactional(readOnly = true)
  public long highestItemId() {
    return items.findMaxId();
  }

  /** Clock with a system fallback, mirroring OrderService's pattern. */
  private Clock clock() {
    return clock != null ? clock : Clock.systemUTC();
  }

  /** Listing TTL with the documented 30-day default as fallback. */
  private Duration listingTtl() {
    return listingProps != null && listingProps.getTtl() != null
        ? listingProps.getTtl() : Duration.ofDays(30);
  }

  /** Renew window with the documented 7-day default as fallback. */
  private Duration renewWindow() {
    return listingProps != null && listingProps.getRenewWindow() != null
        ? listingProps.getRenewWindow() : Duration.ofDays(7);
  }

  /**
   * List view; optionally narrowed to one category and/or a free-text
   * keyword. Two search paths, chosen by the connected database:
   *
   * <ul>
   *   <li>MySQL — {@code MATCH(title, description) AGAINST (? IN NATURAL
   *       LANGUAGE MODE)} served by the FULLTEXT index (Flyway
   *       {@code db/vendor/mysql/V15__item_fulltext_index.sql}), results
   *       relevance-ordered; a zero-total result falls back to the LIKE
   *       path (backlog #439), because MATCH ignores sub-{@code
   *       ft_min_word_len} words and stopwords.
   *   <li>Anything else (local H2) — the original case-insensitive
   *       leading-wildcard LIKE ({@link ItemRepository#findListViewFiltered}).
   * </ul>
   *
   * Both paths stay single-SELECT-per-page (constructor DTO projection on
   * the LIKE path; id-page + fetch-join hydrate on the MySQL path), so the
   * list view never degrades into N+1 lazy loads. The JPQL projections
   * cannot express the nested photo gallery, so the DTOs they build carry
   * an empty gallery and the service merges the real galleries with one
   * additional batch query per page ({@link #withPhotos(List)}) — still
   * bounded, never per-item.
   */
  @Transactional(readOnly = true)
  public Page<ItemDto> listItems(Pageable pageable, Long categoryId, String keyword) {
    return listItems(pageable, categoryId, keyword, null, null, null);
  }

  /**
   * List view with price-range filtering and an allowlisted sort
   * (backlog #96). {@code minPriceCents}/{@code maxPriceCents} are
   * inclusive bounds (null = unbounded); a negative bound, a min above
   * the max, or a sort outside {newest, price-asc, price-desc} is 400 in
   * the envelope — the sort is resolved to a fixed {@link Sort} here,
   * never passed through as a raw property name, so a caller cannot
   * inject an arbitrary ORDER BY. On the MySQL full-text path the price
   * predicate joins the native query and an explicit price sort replaces
   * relevance ordering; the default (newest) keeps relevance ordering
   * there, as before.
   */
  @Transactional(readOnly = true)
  public Page<ItemDto> listItems(Pageable pageable, Long categoryId, String keyword,
                                 Long minPriceCents, Long maxPriceCents, String sort) {
    return listBrowse(pageable, categoryId, keyword, minPriceCents, maxPriceCents, sort,
        List.of());
  }

  /**
   * Caller-aware browse (backlog #187): like the 6-arg browse, except
   * listings by sellers the caller has blocked are excluded — on BOTH
   * search paths (the LIKE projection and the MySQL full-text id query
   * carry the same seller exclusion, and the full-text hydration is
   * filtered against the same set, so no blocked seller's listing can
   * ride either path into the page). A null caller (internal callers)
   * excludes nobody.
   */
  @Transactional(readOnly = true)
  public Page<ItemDto> listItemsForCaller(Pageable pageable, Long categoryId, String keyword,
                                 Long minPriceCents, Long maxPriceCents, String sort,
                                 Long callerId) {
    return listBrowse(pageable, categoryId, keyword, minPriceCents, maxPriceCents, sort,
        blockedSellerIds(callerId));
  }

  /** Default page size for cursor pagination (backlog #334), matching the offset default of 20. */
  static final int CURSOR_DEFAULT_LIMIT = 20;

  /** Hard cap for cursor pagination (backlog #334): one cursor page never scans more than this. */
  static final int CURSOR_MAX_LIMIT = 100;

  /** One cursor page: the rows plus the opaque cursor for the next page, null at the end. */
  public record CursorPage(List<ItemDto> items, String nextCursor) {}

  /** A decoded browse cursor: the (createdAt, id) tuple of the last row the previous page served. */
  record BrowseCursor(Instant createdAt, long id) {}

  /**
   * Encodes a page's last row as an opaque cursor: base64url of
   * {@code "<ISO-8601 createdAt>:<id>"}. The full instant text (not
   * epoch millis) round-trips exactly, so the keyset predicate compares
   * against the stored value the client actually saw — truncating to
   * millis could misplace a row created inside the same millisecond.
   * The id tiebreak makes the tuple unique even when rows share one
   * createdAt instant.
   */
  static String encodeCursor(ItemDto last) {
    String raw = last.createdAt().toString() + ":" + last.id();
    return java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  /** Decodes an opaque cursor; anything malformed is 400 in the envelope. */
  static BrowseCursor decodeCursor(String raw) {
    try {
      String decoded = new String(java.util.Base64.getUrlDecoder().decode(raw),
          java.nio.charset.StandardCharsets.UTF_8);
      int sep = decoded.lastIndexOf(':');
      if (sep <= 0) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid cursor");
      }
      return new BrowseCursor(Instant.parse(decoded.substring(0, sep)),
          Long.parseLong(decoded.substring(sep + 1)));
    } catch (ResponseStatusException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid cursor");
    }
  }

  /**
   * Cursor pagination for the browse list (backlog #334): the stable
   * alternative to offset paging. A page is the rows strictly older
   * than the previous page's last (createdAt, id) tuple in the pinned
   * newest-first order, so a listing created mid-browse can never shift
   * a later page into duplicates or skips — offset paging cannot make
   * that promise. The first page is a request with no cursor (a lone
   * {@code limit} also opens cursor mode).
   *
   * <p>Scope, honestly: cursor mode is defined over the newest-first
   * order only — a price sort with a cursor is 400, because a price
   * keyset would need a different tuple and a different contract, and
   * this slice does not invent one. For the same reason cursor mode
   * always uses the LIKE filter path, never the MySQL full-text path:
   * relevance ordering has no stable keyset, so a keyword filter in
   * cursor mode ranks by recency, not relevance (the offset path keeps
   * full-text ranking on MySQL). The row count is limit + 1 fetched
   * and the extra row is the has-more probe, never served.
   */
  @Transactional(readOnly = true)
  public CursorPage listItemsCursorForCaller(Long categoryId, String keyword,
                                 Long minPriceCents, Long maxPriceCents, String sort,
                                 String cursor, Integer limit, Long callerId) {
    return listCursor(categoryId, keyword, minPriceCents, maxPriceCents, sort, cursor, limit,
        blockedSellerIds(callerId), null);
  }

  /**
   * Cursor pagination for the seller's own list (backlog #334,
   * {@code mine=true}): the same keyset shape over the seller-scoped
   * projection — the seller's RESERVED/SOLD rows ride along, mirroring
   * the offset seller view, and the block set never applies to one's
   * own rows.
   */
  @Transactional(readOnly = true)
  public CursorPage listItemsCursorForSeller(Long sellerId, Long categoryId, String keyword,
                                 Long minPriceCents, Long maxPriceCents, String sort,
                                 String cursor, Integer limit) {
    return listCursor(categoryId, keyword, minPriceCents, maxPriceCents, sort, cursor, limit,
        List.of(), sellerId);
  }

  private CursorPage listCursor(Long categoryId, String keyword,
                                 Long minPriceCents, Long maxPriceCents, String sort,
                                 String cursor, Integer limit,
                                 List<Long> blockedSellerIds, Long sellerId) {
    String canonicalSort = validatePriceRangeAndSort(minPriceCents, maxPriceCents, sort);
    if (!canonicalSort.equals("newest")) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "cursor pagination requires the default newest sort");
    }
    int pageSize = limit == null ? CURSOR_DEFAULT_LIMIT : limit;
    if (pageSize < 1 || pageSize > CURSOR_MAX_LIMIT) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "limit must be between 1 and " + CURSOR_MAX_LIMIT);
    }
    BrowseCursor position = cursor == null ? null : decodeCursor(cursor);
    Pageable probe = PageRequest.of(0, pageSize + 1);
    Instant cursorCreatedAt = position == null ? null : position.createdAt();
    Long cursorId = position == null ? null : position.id();
    List<ItemDto> rows;
    if (sellerId != null) {
      rows = items.findListViewFilteredBySellerAfter(sellerId, categoryId,
          normalizeKeyword(keyword), minPriceCents, maxPriceCents,
          cursorCreatedAt, cursorId, probe);
    } else if (blockedSellerIds.isEmpty()) {
      rows = items.findListViewFilteredAfter(categoryId,
          normalizeKeyword(keyword), minPriceCents, maxPriceCents,
          cursorCreatedAt, cursorId, probe);
    } else {
      rows = items.findListViewFilteredAfterExcludingSellers(categoryId,
          normalizeKeyword(keyword), minPriceCents, maxPriceCents, blockedSellerIds,
          cursorCreatedAt, cursorId, probe);
    }
    boolean hasMore = rows.size() > pageSize;
    List<ItemDto> pageRows = hasMore ? rows.subList(0, pageSize) : rows;
    List<ItemDto> dtos = withPhotos(pageRows);
    String nextCursor = hasMore && !dtos.isEmpty()
        ? encodeCursor(dtos.get(dtos.size() - 1)) : null;
    return new CursorPage(dtos, nextCursor);
  }

  /**
   * Search suggestions (backlog #235): title-prefix matches over the
   * same browseable set the list view shows (EXPIRED/DRAFT and
   * past-deadline AVAILABLE rows excluded, blocked sellers excluded
   * for the caller, #187), alphabetically ordered, capped at
   * {@link #SUGGESTION_LIMIT}. A null, blank or whitespace-only query
   * answers an empty list — never 400, never a wildcard dump: the
   * dropdown simply has nothing to show until the user types. The
   * query is escaped by {@link #normalizeKeyword} before it reaches
   * the repository, so a typed {@code %} or {@code _} matches itself
   * literally instead of acting as a LIKE wildcard.
   */
  @Transactional(readOnly = true)
  public List<ItemSuggestionDto> getItemSuggestions(String rawQuery, Long callerId) {
    if (rawQuery == null || rawQuery.isBlank()) {
      return List.of();
    }
    String prefix = normalizeKeyword(rawQuery);
    Pageable cap = PageRequest.of(0, SUGGESTION_LIMIT);
    List<Long> blocked = blockedSellerIds(callerId);
    return blocked.isEmpty()
        ? items.findTitleSuggestions(prefix, cap)
        : items.findTitleSuggestionsExcludingSellers(prefix, blocked, cap);
  }

  private Page<ItemDto> listBrowse(Pageable pageable, Long categoryId, String keyword,
                                 Long minPriceCents, Long maxPriceCents, String sort,
                                 List<Long> blockedSellerIds) {
    String canonicalSort = validatePriceRangeAndSort(minPriceCents, maxPriceCents, sort);
    if (isMySql() && keyword != null && !keyword.isBlank()) {
      Page<ItemDto> fulltext = searchFulltext(pageable, categoryId, keyword.trim(),
          minPriceCents, maxPriceCents, canonicalSort, blockedSellerIds);
      if (fulltext.getTotalElements() > 0) {
        return fulltext;
      }
      // Zero-result fallback (backlog #439): natural-language MATCH
      // ignores words shorter than ft_min_word_len and stopwords, so a
      // query made only of those ("car", "tv", "ps5") matches nothing
      // even when listings exist. Only a zero-total full-text result
      // falls back to the LIKE path (same filters, same blocked-seller
      // exclusion, same price/sort handling) — a non-empty result keeps
      // relevance ordering untouched, and a beyond-the-end page of a
      // non-empty result (empty content, positive total) never falls
      // back into a duplicate LIKE listing.
    }
    return listLike(pageable, categoryId, keyword, minPriceCents, maxPriceCents,
        canonicalSort, blockedSellerIds);
  }

  /** The LIKE browse path, shared by non-MySQL databases and the #439 fallback. */
  private Page<ItemDto> listLike(Pageable pageable, Long categoryId, String keyword,
                                 Long minPriceCents, Long maxPriceCents,
                                 String canonicalSort, List<Long> blockedSellerIds) {
    Pageable sorted = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
        sortFor(canonicalSort));
    Page<ItemDto> page = blockedSellerIds.isEmpty()
        ? items.findListViewFiltered(categoryId, normalizeKeyword(keyword),
            minPriceCents, maxPriceCents, sorted)
        : items.findListViewFilteredExcludingSellers(categoryId, normalizeKeyword(keyword),
            minPriceCents, maxPriceCents, blockedSellerIds, sorted);
    return new PageImpl<>(withPhotos(page.getContent()), sorted, page.getTotalElements());
  }

  /**
   * "My listings" seller view (backlog #146): the #96 filtered list
   * projection narrowed to one seller via
   * {@link ItemRepository#findListViewFilteredBySeller}. The seller id
   * comes from the caller's JWT (resolved in the controller) — never
   * from a request parameter — so the view can only ever show the
   * caller their own rows, including RESERVED/SOLD rows the seller
   * needs to manage. The MySQL full-text path is deliberately not used
   * here: the seller view is a management list, not a search surface,
   * and the projection path keeps it to the same single SELECT per page
   * (plus the bounded gallery merge) on every database.
   */
  @Transactional(readOnly = true)
  public Page<ItemDto> listItems(Pageable pageable, Long categoryId, String keyword,
                                 Long minPriceCents, Long maxPriceCents, String sort,
                                 Long sellerId) {
    if (sellerId == null) {
      return listItems(pageable, categoryId, keyword, minPriceCents, maxPriceCents, sort);
    }
    String canonicalSort = validatePriceRangeAndSort(minPriceCents, maxPriceCents, sort);
    Pageable sorted = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
        sortFor(canonicalSort));
    Page<ItemDto> page = items.findListViewFilteredBySeller(sellerId, categoryId,
        normalizeKeyword(keyword), minPriceCents, maxPriceCents, sorted);
    return new PageImpl<>(withPhotos(page.getContent()), sorted, page.getTotalElements());
  }

  /**
   * Public storefront for one seller (backlog #174): AVAILABLE listings
   * only, newest first, through
   * {@link ItemRepository#findListViewBySellerAndStatus} plus the same
   * bounded gallery merge as the browse list. The seller id here is the
   * profile being viewed (a path parameter on a public read), unlike
   * the #146 management view above where it is resolved from the
   * caller's token; visibility of the seller row itself (unknown /
   * disabled → 404) is the caller's gate, in SellerProfileService.
   */
  @Transactional(readOnly = true)
  public Page<ItemDto> listAvailableListingsForSeller(Long sellerId, Pageable pageable) {
    Pageable sorted = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
        sortFor("newest"));
    Page<ItemDto> page = items.findListViewBySellerAndStatus(
        sellerId, ItemStatus.AVAILABLE, sorted);
    return new PageImpl<>(withPhotos(page.getContent()), sorted, page.getTotalElements());
  }

  /**
   * Validates the price range and resolves the sort allowlist, returning
   * the canonical sort name. Shared by both search paths so validation
   * behaves identically on H2 and MySQL.
   */
  static String validatePriceRangeAndSort(Long minPriceCents, Long maxPriceCents, String sort) {
    if (minPriceCents != null && minPriceCents < 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "minPriceCents must be >= 0");
    }
    if (maxPriceCents != null && maxPriceCents < 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "maxPriceCents must be >= 0");
    }
    if (minPriceCents != null && maxPriceCents != null && minPriceCents > maxPriceCents) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "minPriceCents must not exceed maxPriceCents");
    }
    if (sort == null || sort.isBlank() || sort.equals("newest")) {
      return "newest";
    }
    if (sort.equals("price-asc") || sort.equals("price-desc")) {
      return sort;
    }
    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown sort: " + sort);
  }

  /** Maps a canonical sort name to a fixed {@link Sort} (never user input). */
  static Sort sortFor(String canonicalSort) {
    return switch (canonicalSort) {
      case "price-asc" -> Sort.by(Sort.Order.asc("priceCents"), Sort.Order.asc("id"));
      case "price-desc" -> Sort.by(Sort.Order.desc("priceCents"), Sort.Order.desc("id"));
      default -> Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"));
    };
  }

  /**
   * Merges the real photo galleries into list-view DTOs. The JPQL
   * constructor projections leave {@link ItemDto#photos()} empty (a
   * projection cannot build a nested collection), so this runs one batch
   * query for the whole page and splices the galleries in, ordered by
   * position. Empty pages skip the query entirely.
   */
  private List<ItemDto> withPhotos(List<ItemDto> dtos) {
    if (dtos.isEmpty()) {
      return dtos;
    }
    List<Long> ids = dtos.stream().map(ItemDto::id).toList();
    Map<Long, List<ItemPhotoDto>> byItem = new HashMap<>();
    for (ItemPhoto photo : itemPhotos.findByItemIdInOrderByPositionAsc(ids)) {
      byItem.computeIfAbsent(photo.getItem().getId(), k -> new ArrayList<>())
          .add(mapper.toPhotoDto(photo));
    }
    return dtos.stream()
        .map(d -> new ItemDto(
            d.id(), d.title(), d.description(), d.priceCents(), d.status(),
            d.sellerId(), d.sellerUsername(), d.categoryId(), d.categoryName(),
            d.photoUrl(), d.createdAt(), d.updatedAt(),
            byItem.getOrDefault(d.id(), List.of()), d.expiresAt(), d.viewCount()))
        .toList();
  }

  /**
   * True when the app is connected to a real MySQL (docker-compose profile
   * or the Testcontainers CI path). Probed once from the JDBC database
   * product name and cached. Any probe failure — including a null/closed
   * data source — falls back to {@code false} (the LIKE path) rather than
   * failing the request.
   */
  boolean isMySql() {
    Boolean cached = mySqlDatabase;
    if (cached != null) {
      return cached;
    }
    boolean detected = false;
    try {
      try (Connection c = dataSource == null ? null : dataSource.getConnection()) {
        if (c != null) {
          detected = c.getMetaData().getDatabaseProductName()
              .toLowerCase(Locale.ROOT).contains("mysql");
        }
      }
    } catch (Exception e) {
      log.warn("Database product probe failed; falling back to LIKE-based listing search", e);
    }
    mySqlDatabase = detected;
    return detected;
  }

  /**
   * MySQL full-text search: fetch the relevance-ordered id page first, then
   * hydrate the rows through the list-view projection in one SELECT and
   * re-apply the relevance order in memory — SQL {@code IN} does not
   * preserve it. The unescaped keyword is passed to {@code MATCH}: unlike
   * LIKE, natural-language mode has no wildcard characters to escape.
   */
  private Page<ItemDto> searchFulltext(Pageable pageable, Long categoryId, String keyword,
                                       Long minPriceCents, Long maxPriceCents,
                                       String canonicalSort, List<Long> blockedSellerIds) {
    Pageable unsorted = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize());
    boolean excluding = blockedSellerIds != null && !blockedSellerIds.isEmpty();
    Page<Long> ids = switch (canonicalSort) {
      case "price-asc" -> excluding
          ? items.findIdsByFulltextPriceAscExcludingSellers(
              categoryId, keyword, minPriceCents, maxPriceCents, blockedSellerIds, unsorted)
          : items.findIdsByFulltextPriceAsc(
              categoryId, keyword, minPriceCents, maxPriceCents, unsorted);
      case "price-desc" -> excluding
          ? items.findIdsByFulltextPriceDescExcludingSellers(
              categoryId, keyword, minPriceCents, maxPriceCents, blockedSellerIds, unsorted)
          : items.findIdsByFulltextPriceDesc(
              categoryId, keyword, minPriceCents, maxPriceCents, unsorted);
      default -> excluding
          ? items.findIdsByFulltextExcludingSellers(
              categoryId, keyword, minPriceCents, maxPriceCents, blockedSellerIds, unsorted)
          : items.findIdsByFulltext(
              categoryId, keyword, minPriceCents, maxPriceCents, unsorted);
    };
    if (ids.isEmpty()) {
      return new PageImpl<>(List.of(), pageable, ids.getTotalElements());
    }
    // Hydrate through the list-view projection (not entity mapping) so the
    // seller username rides along — the entity has no user association the
    // mapper could read. One batch SELECT for the page, relevance order
    // re-applied in memory, galleries merged by withPhotos as on the LIKE
    // path. The hydration is filtered against the same exclusion set
    // (#187): the id query already excludes blocked sellers, and this
    // belt-and-braces filter pins that no blocked seller's DTO can
    // survive hydration even if an id somehow slipped through.
    Map<Long, ItemDto> byId = items.findListViewsByIds(ids.getContent()).stream()
        .collect(Collectors.toMap(ItemDto::id, Function.identity()));
    List<ItemDto> dtos = ids.getContent().stream()
        .map(byId::get)
        .filter(Objects::nonNull)
        // Drafts are seller-private (#198): the full-text id queries
        // already exclude them; this hydration filter pins that no
        // DRAFT DTO can survive even if an id somehow slipped through.
        .filter(d -> d.status() != ItemStatus.DRAFT)
        .filter(d -> !excluding || !blockedSellerIds.contains(d.sellerId()))
        .toList();
    return new PageImpl<>(withPhotos(dtos), pageable, ids.getTotalElements());
  }

  /**
   * Normalizes a raw {@code ?q=} parameter: trims whitespace, treats blank
   * as "no filter", and escapes the LIKE wildcards ({@code %}, {@code _},
   * backslash) so the search string is matched literally.
   */
  static String normalizeKeyword(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    return raw.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  /**
   * Detail view: the projection SELECT carries the category and the seller
   * username (ad-hoc join on the raw sellerId FK); the gallery is merged
   * with the same single batch query the list view uses — two bounded
   * SELECTs total, never a per-item lookup.
   *
   * <p>This is the no-count read (internal callers, unit tests): view
   * counting lives on the caller-aware path,
   * {@link #getItemView(Long, Long, boolean)}.
   */
  @Transactional(readOnly = true)
  public ItemDto getItem(Long id) {
    return loadDetail(id);
  }

  /**
   * The shared detail load: projection + expiry gate + gallery merge.
   * Listing expiry (backlog #177), lazy-on-read: a past-deadline
   * AVAILABLE listing is gone on the public detail read the moment
   * its deadline passes — the documented choice is 404 (identical
   * envelope to an unknown id), not an explicit EXPIRED body: the
   * detail page is a buyer surface, and the seller's own view of the
   * expired row lives on the My-listings list, which still shows it.
   * The nightly ListingExpiryService flips the stored status to
   * EXPIRED; both paths use Item.isExpiredAt semantics, so they can
   * never disagree on the same row.
   */
  private ItemDto loadDetail(Long id) {
    return loadDetail(id, null, false);
  }

  /**
   * Caller-aware detail load (backlog #198): a DRAFT listing is visible
   * only to its seller or an ADMIN — every other caller (including the
   * no-caller internal path) gets the same 404 as an unknown id, never
   * a 403 that would confirm the draft exists. Anonymous callers never
   * reach this code through the controller: the security chain requires
   * a token for the detail route, so they are answered 401 there (the
   * spec's visibility matrix: owner 200, other user 404, anonymous 401).
   */
  private ItemDto loadDetail(Long id, Long callerId, boolean callerIsAdmin) {
    ItemDto dto = items.findDetailViewById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    if (dto.status() == ItemStatus.DRAFT
        && !callerIsAdmin
        && (callerId == null || !callerId.equals(dto.sellerId()))) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found");
    }
    if (dto.status() == ItemStatus.EXPIRED
        || (dto.status() == ItemStatus.AVAILABLE && dto.expiresAt() != null
            && !dto.expiresAt().isAfter(clock().instant()))) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found");
    }
    return withPhotos(List.of(dto)).get(0);
  }

  /** A detail read plus the entity state its ETag validator derives from. */
  public record ItemDetailView(ItemDto dto, long version, java.time.Instant updatedAt) {}

  /**
   * Detail read for the conditional-GET endpoint (backlog #166): the DTO
   * plus the row's optimistic-lock version and updatedAt, so the
   * controller's validator is derived from (id, version, updatedAt) —
   * every write path bumps the version, so a stale validator can never
   * match a changed listing.
   */
  @Transactional(readOnly = true)
  public ItemDetailView getItemView(Long id) {
    return detailView(loadDetail(id), id);
  }

  /**
   * Caller-aware detail read (backlog #186): like {@link #getItemView}
   * but the read also counts as a view when the caller is an
   * authenticated non-seller who is not an ADMIN — the seller checking
   * their own listing and an ADMIN moderating it are not "views", and
   * anonymous callers never reach this read at all (the security chain
   * requires a token for the detail route, so {@code callerId} is only
   * null for internal callers, who likewise do not count).
   *
   * <p>The count is one atomic
   * {@link ItemRepository#incrementViewCount} UPDATE inside this
   * transaction, executed BEFORE the DTO load, so the response carries
   * the post-increment count and two concurrent readers each land
   * exactly one increment — no read-modify-write, no {@code @Version}
   * race, no 409 leaking to a reader. The expiry/404 gate runs first
   * (on the pre-increment projection): a listing that answers 404 is
   * never counted. The counter deliberately does not bump the entity's
   * {@code @Version} or {@code updatedAt} — it is not a listing edit —
   * and the ETag deliberately does NOT change per view: the
   * controller computes its validator over the DTO without the
   * counter (see {@link ItemDto#withoutViewCount()}), so a counting
   * read never invalidates a buyer's cached validator.
   *
   * <p>Recently-viewed trail (backlog #195): the same {@code counts}
   * decision also records the view in the caller's trail via
   * {@link RecentlyViewedService#recordView} — same gate, same
   * transaction, so the counter and the trail can never disagree
   * about which reads "count", a 404 records neither, and list/browse
   * reads (which never reach this method) record neither. Null-guarded
   * like {@link #blockedSellerIds}: direct unit tests built without
   * the trail service skip recording.
   */
  @Transactional
  public ItemDetailView getItemView(Long id, Long callerId, boolean callerIsAdmin) {
    ItemDto probe = items.findDetailViewById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    if (probe.status() == ItemStatus.DRAFT
        && !callerIsAdmin
        && (callerId == null || !callerId.equals(probe.sellerId()))) {
      // Draft privacy (#198): 404, not 403 — see loadDetail's javadoc.
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found");
    }
    if (probe.status() == ItemStatus.EXPIRED
        || (probe.status() == ItemStatus.AVAILABLE && probe.expiresAt() != null
            && !probe.expiresAt().isAfter(clock().instant()))) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found");
    }
    boolean counts = callerId != null && !callerIsAdmin
        && !callerId.equals(probe.sellerId());
    if (counts) {
      items.incrementViewCount(id);
      if (recentlyViewed != null) {
        recentlyViewed.recordView(callerId, id, clock().instant());
      }
    }
    return detailView(loadDetail(id, callerId, callerIsAdmin), id);
  }

  /** Pairs a loaded detail DTO with the entity state its ETag derives from. */
  private ItemDetailView detailView(ItemDto dto, Long id) {
    Item entity = items.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    long version = entity.getVersion() == null ? 0L : entity.getVersion();
    return new ItemDetailView(dto, version, entity.getUpdatedAt());
  }

  /**
   * The listing's current strong ETag (backlog #425): the exact derivation
   * the detail GET serves — SHA-256 of (id, version, updatedAt, full DTO
   * without the view counter) — recomputed from the same projection +
   * gallery merge the detail read uses, but without its DRAFT/expired
   * visibility gates (see {@link #updateItem(Long, ItemUpdateRequest,
   * String)}). The caller passes the already-loaded entity so the
   * version/updatedAt come from the same row the edit will mutate.
   */
  private String currentEtag(Long id, Item item) {
    ItemDto dto = withPhotos(List.of(items.findDetailViewById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"))))
        .get(0);
    long version = item.getVersion() == null ? 0L : item.getVersion();
    return com.toni.marketplace.common.EtagSupport.sha256Hex(
        id + ":" + version + ":" + item.getUpdatedAt() + ":" + dto.withoutViewCount());
  }

  /**
   * Creates a listing for the authenticated user. The seller id is the JWT
   * principal ({@link Long}), never a request parameter — a client cannot
   * post on someone else's behalf. An unknown category id is rejected 404
   * with the JSON envelope before anything is persisted.
   */
  @Transactional
  public ItemDto createItem(Long sellerId, ItemCreateRequest request) {
    // Draft creation (backlog #198): only AVAILABLE (the absent-status
    // default) or DRAFT may be created — any other requested status is
    // 422, so creation can never mint a RESERVED/SOLD/WITHDRAWN/EXPIRED
    // listing out of band.
    if (request.status() != null
        && request.status() != ItemStatus.AVAILABLE
        && request.status() != ItemStatus.DRAFT) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "a listing can only be created as AVAILABLE or DRAFT");
    }
    Category category = null;
    if (request.categoryId() != null) {
      category = categories.findById(request.categoryId())
          .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "category not found"));
    }
    Item item = mapper.toEntity(request, sellerId, category);
    if (item.getStatus() == ItemStatus.DRAFT) {
      // Drafts never expire (#198): no deadline is stamped at create —
      // the #177 clock starts at publish (see publishItem), so a draft
      // left untouched for months is still a draft, never an expiry.
      item.setExpiresAt(null);
    } else {
      // Listing lifetime (backlog #177): every live application-written
      // row carries a deadline — now + app.listings.ttl (default 30 days).
      item.setExpiresAt(clock().instant().plus(listingTtl()));
    }
    Item saved = items.save(item);
    // Price history (backlog #201): creation seeds the first point, in
    // this same transaction — a listing's timeline always starts with
    // the price it was created at (drafts included: the seed is the
    // draft's asking price, readable by its seller like the draft).
    recordPricePoint(saved);
    if (saved.getStatus() == ItemStatus.AVAILABLE) {
      // Seller-follow fan-out (backlog #217): a listing created live
      // (not as a draft — drafts notify on publish, never on create)
      // notifies each of the seller's followers in this same
      // transaction, so a rolled-back create writes no rows.
      notifyFollowers(sellerId, saved.getId());
    }
    return mapper.toDto(saved);
  }

  /**
   * Notifies every follower of {@code sellerId} that a new listing went
   * live (backlog #217), one {@code SELLER_NEW_LISTING} row per
   * follower through the {@code NotificationService.record*} seam —
   * which is where the per-type preference mute (#216) is honoured, so
   * this method itself never checks preferences. The writes join the
   * caller's transaction (a rolled-back publish notifies nobody), and
   * drafts never reach this method — only the two public-publish seams
   * call it ({@link #createItem} for direct AVAILABLE creation and
   * {@link #publishItem} for DRAFT → AVAILABLE). Null-guarded like
   * {@link #blockedSellerIds}: direct unit tests built without the
   * follow store notify nobody.
   */
  private void notifyFollowers(Long sellerId, Long itemId) {
    if (follows == null) {
      return;
    }
    List<Long> followerIds = follows.findFollowerIdsBySellerId(sellerId);
    if (followerIds == null || followerIds.isEmpty()) {
      return;
    }
    for (Long followerId : followerIds) {
      notifications.recordSellerNewListing(followerId, itemId);
    }
  }

  /**
   * Appends one point to a listing's price timeline (backlog #201) at
   * the listing's current price, stamped from the service clock. The
   * only callers are {@link #createItem} (the seed point) and the
   * price-change branch of {@link #updateItem} (an actual change only
   * — a no-op edit never reaches it), always inside the caller's
   * transaction, so a rolled-back write takes its point with it.
   * Status flips and photo changes never call this. Null-guarded like
   * {@link #blockedSellerIds}: direct unit tests built without the
   * history store skip recording.
   */
  private void recordPricePoint(Item item) {
    if (priceHistory == null) {
      return;
    }
    priceHistory.save(new ItemPriceHistory(
        item.getId(), item.getPriceCents(), clock().instant()));
  }

  /**
   * A listing's price timeline, oldest first (backlog #201) — the read
   * behind {@code GET /api/items/{id}/price-history}. Visibility mirrors
   * the detail read ({@link #loadDetail}) and tightens it where the
   * backlog pins it: any authenticated caller may read a live listing's
   * history (prices are public — the current one is on every browse
   * card), a DRAFT answers 404 to everyone but its seller and ADMINs
   * (never a 403 that would confirm the draft exists), a WITHDRAWN
   * listing answers 404 to everyone (moderation took it off the
   * market; its prices are no longer a public surface), and an expired
   * listing answers the same 404 as the detail read. An unknown id is
   * 404. Anonymous callers never reach this code: the security chain
   * requires a token for the route, so they are answered 401 there.
   */
  @Transactional(readOnly = true)
  public List<PriceHistoryPointDto> getPriceHistory(Long id, Long callerId,
                                                    boolean callerIsAdmin) {
    Item item = items.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    if (item.getStatus() == ItemStatus.WITHDRAWN) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found");
    }
    if (item.getStatus() == ItemStatus.DRAFT
        && !callerIsAdmin
        && (callerId == null || !callerId.equals(item.getSellerId()))) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found");
    }
    if (item.getStatus() == ItemStatus.EXPIRED || item.isExpiredAt(clock().instant())) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found");
    }
    if (priceHistory == null) {
      return List.of();
    }
    return priceHistory.findByItemIdOrderByChangedAtAscIdAsc(id).stream()
        .map(p -> new PriceHistoryPointDto(p.getPriceCents(), p.getChangedAt()))
        .toList();
  }

  /**
   * Similar listings for the detail rail (backlog #202) — the read
   * behind {@code GET /api/items/{id}/similar}. A pure query, stated
   * honestly: no recommendation engine, no tracking, no personalisation
   * beyond the caller's own block list. The candidates are the
   * AVAILABLE listings in the source listing's category (the
   * repository query already excludes the source itself and every
   * past-deadline row), minus listings by sellers the caller has
   * blocked (the #187 discipline, applied here against the same block
   * set the browse path uses), ordered by the pinned deterministic
   * order — absolute price distance from the source price, then
   * newest first, then id ascending as the final tiebreak — and
   * capped at {@link #SIMILAR_LIMIT}. An uncategorized source has no
   * same-category peers and answers an empty list. Source visibility
   * mirrors the detail read exactly: an unknown id is 404, a DRAFT
   * answers 404 to everyone but its seller and ADMINs, and an expired
   * listing answers 404 to everyone. Anonymous callers never reach
   * this code: the security chain requires a token for the route.
   */
  @Transactional(readOnly = true)
  public List<ItemDto> getSimilarItems(Long id, Long callerId, boolean callerIsAdmin) {
    ItemDto source = items.findDetailViewById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    if (source.status() == ItemStatus.DRAFT
        && !callerIsAdmin
        && (callerId == null || !callerId.equals(source.sellerId()))) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found");
    }
    if (source.status() == ItemStatus.EXPIRED
        || (source.status() == ItemStatus.AVAILABLE && source.expiresAt() != null
            && !source.expiresAt().isAfter(clock().instant()))) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found");
    }
    if (source.categoryId() == null) {
      return List.of();
    }
    List<Long> blocked = blockedSellerIds(callerId);
    long sourcePrice = source.priceCents() == null ? 0L : source.priceCents();
    List<ItemDto> ranked = items.findSimilarCandidates(source.categoryId(), id).stream()
        .filter(d -> !blocked.contains(d.sellerId()))
        .sorted(java.util.Comparator
            .comparingLong((ItemDto d) -> Math.abs(
                (d.priceCents() == null ? 0L : d.priceCents()) - sourcePrice))
            .thenComparing(ItemDto::createdAt,
                java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
            .thenComparing(ItemDto::id))
        .limit(SIMILAR_LIMIT)
        .toList();
    return withPhotos(ranked);
  }

  /**
   * Publishes a draft (backlog #198): flips DRAFT to AVAILABLE and
   * starts the #177 expiry clock at publish time — {@code expiresAt} is
   * stamped {@code now + app.listings.ttl} here, with the exact same
   * {@link #listingTtl()} computation the AVAILABLE create path uses,
   * never at the draft's creation time. Publishing anything that is not
   * a DRAFT is 422; an unknown id is 404. Ownership/role checks live on
   * the controller's {@code @PreAuthorize} ({@link ItemSecurity#canPublish});
   * the service stays role-agnostic. The deliberate flush mirrors
   * {@link #updateItem}: a concurrent transition surfaces here as a
   * {@code @Version} race mapped to 409 by GlobalExceptionHandler.
   */
  @Transactional
  public ItemDto publishItem(Long id) {
    Item item = items.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    if (item.getStatus() != ItemStatus.DRAFT) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "only a DRAFT listing can be published");
    }
    item.setStatus(ItemStatus.AVAILABLE);
    item.setExpiresAt(clock().instant().plus(listingTtl()));
    items.flush();
    // Seller-follow fan-out (backlog #217): the draft is now public —
    // followers hear about it here, the only publish seam for drafts.
    notifyFollowers(item.getSellerId(), item.getId());
    return mapper.toDto(item);
  }

  /**
   * Removes a listing permanently, and best-effort deletes its stored
   * photos — both the legacy {@code photoUrl} file and every gallery row's
   * file — so a deleted listing stops leaking files under
   * {@code /uploads/}. The row delete (which cascades to the gallery rows)
   * is forced (flush) before the filesystem is touched: a database-level
   * failure must surface first, so a failed row delete never leaves behind
   * a prematurely deleted file. Role checks live on the controller's
   * {@code @PreAuthorize}; the service stays role-agnostic.
   */
  @Transactional
  public void deleteItem(Long id) {
    Item item = items.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    List<String> photoUrls = new ArrayList<>();
    photoUrls.add(item.getPhotoUrl());
    photoUrls.addAll(itemPhotos.findByItemIdOrderByPositionAsc(id).stream()
        .map(ItemPhoto::getUrl)
        .toList());
    items.delete(item);
    items.flush();
    for (String url : photoUrls) {
      deletePhotoBestEffort(url);
    }
  }

  /**
   * Edits a listing's editable fields (title, description, price, category)
   * for the seller or an ADMIN. Ownership/role checks live on the
   * controller's {@code @PreAuthorize} ({@link ItemSecurity}); the service
   * stays role-agnostic.
   *
   * <p>All request fields are nullable: {@code null} means "leave the field
   * alone" (partial update — there is deliberately no way to clear a
   * category through this endpoint). A blank-but-present title is 400;
   * the size/positivity rules are enforced by the controller's
   * {@code @Valid}. An unknown {@code categoryId} is 404 before anything
   * is persisted.
   *
   * <p>Price integrity: the price may not move on a RESERVED listing (422)
   * — a live order snapshotted {@code amountCents} at creation (see the
   * order package), so editing the price under it would rewrite history.
   * The same holds for SOLD (the listing is final). Price edits on
   * AVAILABLE listings are allowed.
   *
   * <p>The write is optimistic-locked via {@code Item.@Version}, so a
   * concurrent edit fails fast instead of silently overwriting. The flush
   * below surfaces a lost race inside this transaction as
   * {@code ObjectOptimisticLockingFailureException}, which
   * {@code GlobalExceptionHandler} maps to 409 "listing was modified —
   * reload and retry" (backlog #147); without it the version check would
   * happen at commit and — under a surrounding transaction — possibly
   * outside the request entirely.
   *
   * <p>Conditional edit (backlog #425): the three-argument overload takes
   * the caller's {@code If-Match} validator; a present-but-stale one is
   * refused 412 before any mutation, a missing one keeps the
   * unconditional behaviour of this overload.
   */
  @Transactional
  public ItemDto updateItem(Long id, ItemUpdateRequest request) {
    return updateItem(id, request, null);
  }

  /**
   * Conditional edit (backlog #425): like
   * {@link #updateItem(Long, ItemUpdateRequest)} but an {@code If-Match}
   * validator, when present, must match the listing's current strong ETag
   * (the same (id, version, updatedAt, full DTO) derivation the detail
   * GET serves — see {@link #currentEtag}) or the edit is refused 412 in
   * the envelope and nothing is applied. The check runs inside the edit's
   * transaction, before any mutation, so a stale validator can never
   * half-apply; a concurrent edit landing between the check and the flush
   * still loses its {@code @Version} race to 409, exactly as an
   * unconditional edit would. The validator is recomputed without the
   * detail read's visibility gates (a seller's own DRAFT 404s for
   * everyone else on the read path but is editable here, and its editor
   * holds the ETag their own detail GET served) — the edit endpoint's
   * {@code @PreAuthorize} stays the authority on who may edit.
   */
  @Transactional
  public ItemDto updateItem(Long id, ItemUpdateRequest request, String ifMatch) {
    Item item = items.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    if (ifMatch != null && !ifMatch.isBlank()
        && !com.toni.marketplace.common.EtagSupport.matchesIfMatch(
            ifMatch, currentEtag(id, item))) {
      throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED,
          "listing was modified — reload and retry");
    }
    Category category = null;
    if (request.categoryId() != null) {
      category = categories.findById(request.categoryId())
          .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "category not found"));
    }
    if (request.title() != null) {
      if (request.title().isBlank()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "title must not be blank");
      }
      item.setTitle(request.title());
    }
    if (request.description() != null) {
      item.setDescription(request.description());
    }
    Long oldPriceCents = item.getPriceCents();
    boolean priceDropped = false;
    boolean priceChanged = false;
    if (request.priceCents() != null && !request.priceCents().equals(item.getPriceCents())) {
      // Price is editable on AVAILABLE and DRAFT listings (#198: a draft
      // has no buyer, so nothing snapshotted its price); RESERVED/SOLD
      // (and every other state) stay locked as before.
      if (item.getStatus() != ItemStatus.AVAILABLE && item.getStatus() != ItemStatus.DRAFT) {
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
            "price is locked while the listing has a buyer");
      }
      item.setPriceCents(request.priceCents());
      priceDropped = request.priceCents() < oldPriceCents;
      priceChanged = true;
    }
    if (category != null) {
      item.setCategory(category);
    }
    // Draft/publish status on the edit path (backlog #198): an optional
    // status of AVAILABLE or DRAFT moves the listing between the two —
    // to DRAFT clears the expiry deadline (drafts never expire), to
    // AVAILABLE stamps a fresh deadline (the #177 clock starts at
    // publish, exactly as in publishItem). Any other requested value,
    // and any status change on a listing that is neither AVAILABLE nor
    // DRAFT, is 422. A request naming the current status is a no-op
    // (in particular it does NOT reset a live listing's deadline).
    if (request.status() != null && request.status() != item.getStatus()) {
      if (request.status() != ItemStatus.AVAILABLE && request.status() != ItemStatus.DRAFT) {
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
            "a listing edit can only set status to AVAILABLE or DRAFT");
      }
      if (item.getStatus() != ItemStatus.AVAILABLE && item.getStatus() != ItemStatus.DRAFT) {
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
            "only an AVAILABLE or DRAFT listing can change draft status");
      }
      item.setStatus(request.status());
      if (request.status() == ItemStatus.DRAFT) {
        item.setExpiresAt(null);
      } else {
        item.setExpiresAt(clock().instant().plus(listingTtl()));
      }
    } else if (request.status() != null
        && request.status() != ItemStatus.AVAILABLE
        && request.status() != ItemStatus.DRAFT) {
      // Same-status no-op above must not smuggle an illegal value past
      // the guard when the listing already carries it is impossible for
      // AVAILABLE/DRAFT, but a RESERVED/SOLD row "edited" to its own
      // status is still not a draft-endpoint transition — reject it.
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "a listing edit can only set status to AVAILABLE or DRAFT");
    }
    // Flush deliberately inside the transaction (not at commit), mirroring
    // OrderService.pay(): a concurrent edit of the same listing between
    // read and write surfaces here as ObjectOptimisticLockingFailureException
    // and is mapped to 409 by GlobalExceptionHandler (backlog #147).
    items.flush();
    if (priceChanged) {
      // Price history (backlog #201): an actual price change appends
      // exactly one point, after the flush — a 409 race loss throws
      // before this point, so a failed edit records nothing, and a
      // status-only or photo edit never reaches the flag at all.
      recordPricePoint(item);
    }
    if (priceDropped) {
      notifyFavoritePriceDrop(item, request.priceCents());
    }
    return mapper.toDto(item);
  }

  /**
   * Price-drop fan-out for saved listings (backlog #189), run inside
   * the edit's transaction AFTER the deliberate flush above — a 409
   * race loss throws before this point, so a failed edit notifies
   * nobody and advances no snapshot, and a rolled-back edit takes its
   * notification rows with it.
   *
   * <p>Each favoriter whose favorite-time price snapshot is above the
   * new price gets exactly one FAVORITE_PRICE_DROP row carrying their
   * snapshot (old) and the new price, and their snapshot advances to
   * the new price in the same transaction: a second, deeper drop
   * notifies again, while a repeat edit at the same price — or a
   * rise followed by a drop that stays above the snapshot — stays
   * silent. The seller is never notified about their own listing
   * (their snapshot still advances, so the baseline stays honest).
   * A legacy row without a snapshot is baselined silently at the new
   * price. Deleting the favorite removes the row, so an unsaved
   * listing can never notify. Null-guarded like {@link
   * #blockedSellerIds}: direct unit tests built without the favorite
   * store or the notification service skip the fan-out.
   */
  private void notifyFavoritePriceDrop(Item item, long newPriceCents) {
    if (favorites == null || notifications == null) {
      return;
    }
    for (Favorite favorite : favorites.findByItemId(item.getId())) {
      Long snapshot = favorite.getPriceSnapshotCents();
      if (snapshot == null) {
        favorite.advancePriceSnapshot(newPriceCents);
        continue;
      }
      if (snapshot <= newPriceCents) {
        continue;
      }
      favorite.advancePriceSnapshot(newPriceCents);
      if (favorite.getUserId().equals(item.getSellerId())) {
        continue;
      }
      notifications.recordFavoritePriceDrop(
          favorite.getUserId(), item.getId(), snapshot, newPriceCents);
    }
  }

  /**
   * Marks a listing SOLD. Only the AVAILABLE → SOLD and RESERVED → SOLD
   * transitions exist: the requested value must be {@link ItemStatus#SOLD}
   * (this endpoint marks listings sold, it is not a general status machine)
   * and a listing that is already SOLD has no onward transition. Both
   * violations are answered 422 with the JSON envelope. The flip is
   * optimistic-locked via {@code Item.@Version}, so a concurrent flip fails
   * fast instead of silently overwriting; the flush below surfaces a lost
   * race inside this transaction and {@code GlobalExceptionHandler} maps
   * it to 409 "listing was modified — reload and retry" (backlog #147),
   * mirroring {@link #updateItem}.
   *
   * <p>Ownership/role checks live on the controller's {@code @PreAuthorize}
   * ({@link ItemSecurity}); the service stays role-agnostic.
   */
  @Transactional
  public ItemDto markSold(Long id, ItemStatus requested) {
    Item item = items.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    if (requested != ItemStatus.SOLD) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "only the SOLD transition is supported on this endpoint");
    }
    if (item.getStatus() != ItemStatus.AVAILABLE && item.getStatus() != ItemStatus.RESERVED) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "item is already SOLD");
    }
    item.setStatus(ItemStatus.SOLD);
    // Flush deliberately inside the transaction (not at commit), mirroring
    // updateItem: a concurrent write to the same listing between read and
    // write surfaces here as ObjectOptimisticLockingFailureException and
    // is mapped to 409 by GlobalExceptionHandler (backlog #147).
    items.flush();
    return mapper.toDto(item);
  }

  /**
   * Attaches a photo to a listing: validates and stores the upload, then
   * records its public URL path ({@code /uploads/<uuid>.<ext>}) on the item.
   * Replacing an existing photo best-effort deletes the old file, so
   * repeated photo uploads stop leaking one file per replace. Ownership/role
   * checks live on the controller's {@code @PreAuthorize}
   * ({@link ItemSecurity}); the service stays role-agnostic.
   *
   * <p>Ordering is deliberate: the new file is stored <i>first</i>, so a
   * validation failure throws before the old URL is touched — a rejected
   * upload never deletes the listing's current photo. The old file is only
   * removed after the URL has been replaced.
   *
   * <p>Note: the file is written to disk before the transaction commits, so
   * a rollback after a successful write can leave an orphan file — the
   * nightly {@code OrphanUploadSweeper} (backlog #103) deletes files no
   * row references once they outlive the {@code app.uploads.orphan-grace}
   * window.
   */
  @Transactional
  public ItemDto attachPhoto(Long itemId, MultipartFile file) {
    Item item = items.findById(itemId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    String newUrl = imageStorage.store(file);
    String oldUrl = item.getPhotoUrl();
    item.setPhotoUrl(newUrl);
    if (!Objects.equals(oldUrl, newUrl)) {
      deletePhotoBestEffort(oldUrl);
    }
    return mapper.toDto(item);
  }

  /**
   * Appends a photo to a listing's gallery: validates and stores the
   * upload, then records its public URL path ({@code /uploads/<uuid>.<ext>})
   * as a new gallery row at the next position. The first photo in the
   * gallery is the listing's primary photo. A listing holds at most
   * {@value #MAX_PHOTOS} photos — beyond that the request is answered 422
   * with the JSON envelope. Ownership/role checks live on the controller's
   * {@code @PreAuthorize} ({@link ItemSecurity}); the service stays
   * role-agnostic.
   *
   * <p>Ordering is deliberate: the new file is stored <i>first</i>, so a
   * validation failure throws before any row is touched — a rejected upload
   * never leaves a dangling gallery row.
   *
   * <p>Note: the file is written to disk before the transaction commits, so
   * a rollback after a successful write can leave an orphan file — accepted
   * at this scale (same trade-off as {@link #attachPhoto}).
   */
  @Transactional
  public ItemDto addPhoto(Long itemId, MultipartFile file) {
    Item item = items.findById(itemId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    if (itemPhotos.countByItemId(itemId) >= MAX_PHOTOS) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "photo limit reached: a listing holds at most " + MAX_PHOTOS + " photos");
    }
    String url = imageStorage.store(file);
    int position = itemPhotos.findTopByItemIdOrderByPositionDesc(itemId)
        .map(p -> p.getPosition() + 1)
        .orElse(0);
    ItemPhoto photo = itemPhotos.save(new ItemPhoto(item, url, position));
    item.getPhotos().add(photo);
    return mapper.toDto(item);
  }

  /**
   * Removes one gallery photo: deletes the row and best-effort deletes its
   * file (reusing {@link #deletePhotoBestEffort}, so a disk hiccup can never
   * roll back the row delete). The lookup is scoped to the listing — a
   * photo id from another listing is 404, never a cross-listing delete.
   * The photo is detached from the item's in-memory collection first: the
   * {@code cascade = ALL} on {@link Item#getPhotos()} would otherwise
   * re-save the deleted row on flush. Ownership/role checks live on the
   * controller's {@code @PreAuthorize}; the service stays role-agnostic.
   */
  @Transactional
  public void deletePhoto(Long itemId, Long photoId) {
    ItemPhoto photo = itemPhotos.findByIdAndItemId(photoId, itemId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "photo not found"));
    String url = photo.getUrl();
    photo.getItem().getPhotos().removeIf(p -> photoId.equals(p.getId()));
    itemPhotos.delete(photo);
    itemPhotos.flush();
    deletePhotoBestEffort(url);
  }

  /**
   * Reorders a listing's gallery (backlog #162): {@code photoIds} must
   * be an exact permutation of the gallery's current photo ids — a
   * missing, extra, duplicated, null or foreign (another listing's)
   * id is answered 400 with the JSON envelope and nothing moves, so a
   * stale editor can never silently drop a photo by saving an old
   * list. Positions are rewritten {@code 0..n-1} in request order (the
   * first id becomes the primary photo) in this one transaction.
   *
   * <p>The rows carry {@code ItemPhoto.@Version} (Flyway V32), and the
   * flush below is deliberate, mirroring {@link #updateItem}: a
   * concurrent reorder (or photo delete) of the same gallery landing
   * between the read and this write surfaces here as
   * {@code ObjectOptimisticLockingFailureException}, which
   * {@code GlobalExceptionHandler} maps to 409 "listing was modified —
   * reload and retry" (backlog #147). Ownership/role checks live on
   * the controller's {@code @PreAuthorize} ({@link ItemSecurity});
   * the service stays role-agnostic.
   */
  @Transactional
  public ItemDto reorderPhotos(Long itemId, List<Long> photoIds) {
    Item item = items.findById(itemId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    List<ItemPhoto> current = itemPhotos.findByItemIdOrderByPositionAsc(itemId);
    Map<Long, ItemPhoto> byId = current.stream()
        .collect(Collectors.toMap(ItemPhoto::getId, Function.identity()));
    if (photoIds == null
        || photoIds.size() != current.size()
        || photoIds.stream().anyMatch(Objects::isNull)
        || !new HashSet<>(photoIds).equals(byId.keySet())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "photoIds must list every photo in the gallery exactly once");
    }
    for (int i = 0; i < photoIds.size(); i++) {
      byId.get(photoIds.get(i)).setPosition(i);
    }
    // Flush deliberately inside the transaction (not at commit), so a
    // lost @Version race surfaces here and is mapped to 409 — see the
    // javadoc above.
    itemPhotos.flush();
    ItemDto base = mapper.toDto(item);
    List<ItemPhotoDto> ordered = photoIds.stream()
        .map(id -> mapper.toPhotoDto(byId.get(id)))
        .toList();
    return new ItemDto(base.id(), base.title(), base.description(), base.priceCents(),
        base.status(), base.sellerId(), base.sellerUsername(), base.categoryId(),
        base.categoryName(), base.photoUrl(), base.createdAt(), base.updatedAt(), ordered,
        base.expiresAt(), base.viewCount());
  }

  /**
   * Renews a listing's lifetime (backlog #177): resets
   * {@code expiresAt} to {@code now + app.listings.ttl} and, for a
   * listing the nightly job already flipped, moves EXPIRED back to
   * AVAILABLE. Only an expired listing (stored EXPIRED, or AVAILABLE
   * past its deadline) or a live AVAILABLE listing whose deadline is
   * inside the renew window ({@code app.listings.renew-window},
   * default 7 days) may renew — a live listing with a distant deadline
   * is 422, as are RESERVED / SOLD / WITHDRAWN listings (a live order
   * or a terminal state is never a renewal candidate). Ownership/role
   * checks live on the controller's {@code @PreAuthorize}
   * ({@link ItemSecurity#canRenew}); the service stays role-agnostic.
   *
   * <p>The write is optimistic-locked via {@code Item.@Version} with a
   * deliberate flush, mirroring {@link #updateItem}: a concurrent
   * transition between read and write surfaces here as
   * {@code ObjectOptimisticLockingFailureException} and is mapped to
   * 409 by {@code GlobalExceptionHandler}.
   */
  @Transactional
  public ItemDto renewItem(Long id) {
    Item item = items.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "item not found"));
    Instant now = clock().instant();
    boolean expired = item.getStatus() == ItemStatus.EXPIRED || item.isExpiredAt(now);
    boolean expiring = item.getStatus() == ItemStatus.AVAILABLE
        && item.getExpiresAt() != null
        && !item.getExpiresAt().isAfter(now.plus(renewWindow()));
    if (!expired && !expiring) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          item.getStatus() == ItemStatus.AVAILABLE
              ? "listing is not expired or expiring yet"
              : "only an expired or expiring AVAILABLE listing can be renewed");
    }
    item.setStatus(ItemStatus.AVAILABLE);
    item.setExpiresAt(now.plus(listingTtl()));
    items.flush();
    return mapper.toDto(item);
  }

  /**
   * Flips one past-deadline AVAILABLE listing to EXPIRED (backlog
   * #177) — the per-row half of {@link ListingExpiryService}, in its
   * own transaction through the service proxy so one row's failure
   * cannot roll back the batch. The re-check uses
   * {@link Item#isExpiredAt} — the same definition the lazy read paths
   * use — so the job and the reads never disagree on a row: a listing
   * renewed between the worklist scan and this transaction is no
   * longer expired here and is skipped (returns false), and a
   * concurrent transition mid-flush loses its {@code @Version} race
   * to the caller's skip handling.
   */
  @Transactional
  public boolean expireListing(Long id, Instant now) {
    Item item = items.findById(id).orElse(null);
    if (item == null || !item.isExpiredAt(now)) {
      return false;
    }
    item.setStatus(ItemStatus.EXPIRED);
    items.flush();
    return true;
  }

  /**
   * Removes the file behind a stored photo URL without touching the
   * database transaction. A filesystem failure is logged and swallowed, so
   * it can never roll back (or block) the row operation it accompanies —
   * the row is the source of truth and the file is just its attachment.
   * A leftover file on a disk failure is the accepted cost; it is inert
   * (unreferenced) rather than a broken reference.
   */
  private void deletePhotoBestEffort(String publicPath) {
    if (publicPath == null || publicPath.isBlank()) {
      return;
    }
    try {
      if (imageStorage.delete(publicPath)) {
        log.debug("deleted orphaned upload {}", publicPath);
      }
    } catch (IOException e) {
      log.warn("could not delete upload {} — row operation proceeds, file left on disk",
          publicPath, e);
    }
  }
}
