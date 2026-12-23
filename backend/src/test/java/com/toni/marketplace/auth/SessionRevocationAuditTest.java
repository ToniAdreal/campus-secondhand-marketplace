package com.toni.marketplace.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.toni.marketplace.audit.AuditAction;
import com.toni.marketplace.audit.AuditLog;
import com.toni.marketplace.audit.AuditLogRepository;
import com.toni.marketplace.audit.AuditTargetType;
import com.toni.marketplace.notification.Notification;
import com.toni.marketplace.notification.NotificationRepository;
import com.toni.marketplace.notification.NotificationType;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

/**
 * Audit rows for session revocation (backlog #437) end-to-end via
 * MockMvc: revoking one session writes exactly one
 * {@code SESSION_REVOKED} row targeting the family's live
 * {@code refresh_token} row; revoke-others writes one
 * {@code SESSIONS_REVOKED_OTHERS} row per revoked family; a re-revoke
 * of an already-dead family writes none; deleting a trusted device
 * writes one {@code TRUSTED_DEVICE_REMOVED} row; and the #191
 * oldest-session eviction still writes no audit row at all — its
 * {@code SESSION_EVICTED} notification is the record.
 *
 * <p>The session cap is pinned to 3 for this class so the eviction
 * test needs only four families; the other tests stay under it.
 * The application {@code Clock} bean is replaced with a
 * {@link MutableClock} so the already-dead family can be produced
 * deterministically by advancing past the 7 d refresh TTL.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional // each test rolls back the users it creates
@TestPropertySource(properties = "app.auth.max-sessions-per-user=3")
class SessionRevocationAuditTest {

  @TestConfiguration
  static class ControllableClock {
    @Bean
    @Primary
    MutableClock testClock() {
      return new MutableClock();
    }
  }

  private static final String PASSWORD = "s3cret-pass1";

  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private RefreshTokenRepository refreshTokens;

  @Autowired
  private TrustedDeviceRepository trustedDevices;

  @Autowired
  private AuditLogRepository auditLog;

  @Autowired
  private NotificationRepository notifications;

  @Autowired
  private UserRepository users;

  @Autowired
  private MutableClock clock;

  @Test
  void singleRevokeWritesOneRowTargetingTheLiveRefreshTokenRow() throws Exception {
    MvcResult registered = registerResult("audit-one");
    loginResult("audit-one");
    String access = accessToken(registered);
    Cookie cookieA = refreshCookie(registered);

    String otherFamily = otherSessionId(access, cookieA);
    Long rowId = liveRowId(otherFamily);

    mockMvc.perform(delete("/api/auth/sessions/" + otherFamily)
            .header("Authorization", "Bearer " + access))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(0));

    List<AuditLog> rows =
        auditLog.findByTargetTypeAndTargetIdOrderByIdAsc(AuditTargetType.SESSION, rowId);
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0).getAction()).isEqualTo(AuditAction.SESSION_REVOKED);
    assertThat(rows.get(0).getActorUserId()).isEqualTo(userId("audit-one"));
    assertThat(auditLog.countByAction(AuditAction.SESSION_REVOKED)).isEqualTo(1);
  }

  @Test
  void revokeOthersWritesOneRowPerRevokedFamily() throws Exception {
    registerResult("audit-others");
    MvcResult second = loginResult("audit-others");
    loginResult("audit-others");
    String accessB = accessToken(second);
    Cookie cookieB = refreshCookie(second);

    // Presenting the middle session, the other two families are the
    // registration's and the third login's.
    List<String> otherFamilies = otherSessionIds(accessB, cookieB);
    assertThat(otherFamilies).hasSize(2);
    List<Long> rowIds = otherFamilies.stream().map(this::liveRowId).toList();

    mockMvc.perform(post("/api/auth/sessions/revoke-others")
            .header("Authorization", "Bearer " + accessB)
            .cookie(cookieB))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.revokedCount").value(2));

    assertThat(auditLog.countByAction(AuditAction.SESSIONS_REVOKED_OTHERS)).isEqualTo(2);
    for (Long rowId : rowIds) {
      List<AuditLog> rows =
          auditLog.findByTargetTypeAndTargetIdOrderByIdAsc(AuditTargetType.SESSION, rowId);
      assertThat(rows).hasSize(1);
      assertThat(rows.get(0).getAction()).isEqualTo(AuditAction.SESSIONS_REVOKED_OTHERS);
      assertThat(rows.get(0).getActorUserId()).isEqualTo(userId("audit-others"));
    }
  }

  @Test
  void reRevokeOfAnAlreadyDeadFamilyWritesNoRow() throws Exception {
    MvcResult registered = registerResult("audit-dead");
    loginResult("audit-dead");
    String access = accessToken(registered);
    Cookie cookieA = refreshCookie(registered);

    String deadFamily = otherSessionId(access, cookieA);

    // Past the 7 d refresh TTL the family holds no live row: it is
    // already dead, so revoking it must write no audit row — but the
    // rows still exist, so the endpoint still answers 200.
    clock.advance(Duration.ofDays(8));
    MvcResult fresh = loginResult("audit-dead");
    mockMvc.perform(delete("/api/auth/sessions/" + deadFamily)
            .header("Authorization", "Bearer " + accessToken(fresh)))
        .andExpect(status().isOk());
    assertThat(auditLog.countByAction(AuditAction.SESSION_REVOKED)).isZero();

    // The family is gone now — a second delete 404s and still writes
    // nothing.
    mockMvc.perform(delete("/api/auth/sessions/" + deadFamily)
            .header("Authorization", "Bearer " + accessToken(fresh)))
        .andExpect(status().isNotFound());
    assertThat(auditLog.countByAction(AuditAction.SESSION_REVOKED)).isZero();
  }

  @Test
  void revokeOthersTwiceWritesRowsOnlyOnce() throws Exception {
    registerResult("audit-twice");
    MvcResult second = loginResult("audit-twice");
    String accessB = accessToken(second);
    Cookie cookieB = refreshCookie(second);

    mockMvc.perform(post("/api/auth/sessions/revoke-others")
            .header("Authorization", "Bearer " + accessB)
            .cookie(cookieB))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.revokedCount").value(1));
    assertThat(auditLog.countByAction(AuditAction.SESSIONS_REVOKED_OTHERS)).isEqualTo(1);

    // Idempotent re-revoke: nothing left to revoke, no second row.
    // The same access token is still inside the 10 min step-up window.
    mockMvc.perform(post("/api/auth/sessions/revoke-others")
            .header("Authorization", "Bearer " + accessB)
            .cookie(cookieB))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.revokedCount").value(0));
    assertThat(auditLog.countByAction(AuditAction.SESSIONS_REVOKED_OTHERS)).isEqualTo(1);
  }

  @Test
  void trustedDeviceDeleteWritesOneRowTargetingTheDeviceRow() throws Exception {
    MvcResult registered = registerResult("audit-device");
    long uid = userId("audit-device");
    TrustedDevice device = trustedDevices.save(new TrustedDevice(uid,
        JwtTokenService.sha256Hex("audit-device-token"), "test-agent", "10.209.0.1",
        Instant.now().plusSeconds(86400)));

    mockMvc.perform(delete("/api/auth/trusted-devices/" + device.getId())
            .header("Authorization", "Bearer " + accessToken(registered)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(0));

    List<AuditLog> rows = auditLog.findByTargetTypeAndTargetIdOrderByIdAsc(
        AuditTargetType.TRUSTED_DEVICE, device.getId());
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0).getAction()).isEqualTo(AuditAction.TRUSTED_DEVICE_REMOVED);
    assertThat(rows.get(0).getActorUserId()).isEqualTo(uid);
    assertThat(auditLog.countByAction(AuditAction.TRUSTED_DEVICE_REMOVED)).isEqualTo(1);
  }

  @Test
  void oldestSessionEvictionWritesNoAuditRow() throws Exception {
    registerResult("audit-evict");
    loginResult("audit-evict");
    loginResult("audit-evict");
    // The fourth live family (cap is 3) evicts the oldest: the
    // registration's.
    MvcResult fourth = loginResult("audit-evict");

    assertThat(sessionCount(accessToken(fourth))).isEqualTo(3);
    assertThat(evictionsOf(userId("audit-evict"))).hasSize(1);
    assertThat(auditLog.countByAction(AuditAction.SESSION_REVOKED)).isZero();
    assertThat(auditLog.countByAction(AuditAction.SESSIONS_REVOKED_OTHERS)).isZero();
  }

  // -- helpers -------------------------------------------------------

  private long userId(String username) {
    return users.findByUsernameIgnoreCase(username).orElseThrow().getId();
  }

  /** The live refresh_token row id of one family. */
  private Long liveRowId(String familyJti) {
    return refreshTokens.findByFamilyJti(familyJti).stream()
        .filter(row -> !row.isRevoked())
        .findFirst().orElseThrow()
        .getId();
  }

  private List<Notification> evictionsOf(long userId) {
    return notifications.findAll().stream()
        .filter(n -> n.getRecipientId() == userId)
        .filter(n -> n.getType() == NotificationType.SESSION_EVICTED)
        .sorted(Comparator.comparing(Notification::getId))
        .toList();
  }

  private int sessionCount(String accessToken) throws Exception {
    MvcResult listed = mockMvc.perform(get("/api/auth/sessions")
            .header("Authorization", "Bearer " + accessToken))
        .andExpect(status().isOk())
        .andReturn();
    List<?> sessions = JsonPath.read(listed.getResponse().getContentAsString(), "$.data");
    return sessions.size();
  }

  /** The session id of the non-current entry when presenting {@code cookie}. */
  private String otherSessionId(String access, Cookie cookie) throws Exception {
    return otherSessionIds(access, cookie).get(0);
  }

  /** The session ids of every non-current entry when presenting {@code cookie}. */
  private List<String> otherSessionIds(String access, Cookie cookie) throws Exception {
    MvcResult listed = mockMvc.perform(get("/api/auth/sessions")
            .header("Authorization", "Bearer " + access)
            .cookie(cookie))
        .andExpect(status().isOk())
        .andReturn();
    List<Map<String, Object>> sessions = sessionsOf(listed);
    return sessions.stream()
        .filter(s -> !Boolean.TRUE.equals(s.get("current")))
        .map(s -> s.get("id").toString())
        .toList();
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> sessionsOf(MvcResult listed) throws Exception {
    return JsonPath.read(listed.getResponse().getContentAsString(), "$.data");
  }

  private MvcResult registerResult(String username) throws Exception {
    return mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"username\":\"" + username + "\",\"email\":\"" + username
                + "@example.com\",\"password\":\"" + PASSWORD + "\"}"))
        .andExpect(status().isOk())
        .andReturn();
  }

  private MvcResult loginResult(String username) throws Exception {
    return mockMvc.perform(post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"usernameOrEmail\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}"))
        .andExpect(status().isOk())
        .andReturn();
  }

  private String accessToken(MvcResult result) throws Exception {
    return JsonPath.read(result.getResponse().getContentAsString(), "$.data.accessToken");
  }

  private Cookie refreshCookie(MvcResult result) {
    return result.getResponse().getCookie("refresh_token");
  }
}
