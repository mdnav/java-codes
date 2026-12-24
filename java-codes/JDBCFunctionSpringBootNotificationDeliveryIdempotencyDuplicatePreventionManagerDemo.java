/*
 * Program 246: Spring Boot Notification Delivery Idempotency and
 * Duplicate Prevention Manager.
 *
 * Java 17+, Spring Boot 3.x: web, jdbc, security, validation, mail, PostgreSQL.
 * Existing authentication table: sb_users(username,password_hash).
 *
 * APIs (HTTP Basic):
 * POST /api/notification-idempotency/requests
 * GET  /api/notification-idempotency/requests/{id}
 * POST /api/notification-idempotency/requests/{id}/claim
 * POST /api/notification-idempotency/requests/{id}/complete
 * POST /api/notification-idempotency/requests/{id}/fail
 * GET  /api/notification-idempotency/requests?limit=100
 *
 * Workflow:
 * 1. Client supplies a stable Idempotency-Key for one logical notification.
 * 2. Registration stores a SHA-256 hash of the key and a hash of the payload.
 * 3. Reusing the key with a different payload returns HTTP 409.
 * 4. Workers claim atomically with a lease token and lease expiry.
 * 5. Completion is accepted only for the active lease token.
 * 6. An ambiguous send result is marked UNKNOWN and is never auto-retried.
 *
 * Apply migration SQL below before starting the application.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@SpringBootApplication
public class JDBCFunctionSpringBootNotificationDeliveryIdempotencyDuplicatePreventionManagerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationDeliveryIdempotencyDuplicatePreventionManagerDemo.class,
            args);
    }
}

@org.springframework.context.annotation.Configuration
class NotificationIdempotencySecurityConfiguration {
    @Bean
    UserDetailsService notificationIdempotencyUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                "SELECT password_hash FROM sb_users WHERE username=?",
                (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                .authorities("NOTIFICATION_IDEMPOTENCY_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain notificationIdempotencySecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/api/notification-idempotency/**").authenticated())
            .httpBasic(Customizer.withDefaults()).build();
    }
}

record RegisterNotificationRequest(
    @NotBlank @Size(max = 200) String idempotencyKey,
    @NotBlank @Size(max = 254) String recipient,
    @NotBlank @Size(max = 180) String subject,
    @NotBlank @Size(max = 10000) String body) {}

record ClaimNotificationRequest(@Size(max = 100) String workerId,
    Integer leaseSeconds) {}

record CompleteNotificationRequest(@NotBlank String leaseToken,
    @Size(max = 160) String providerMessageId) {}

record FailNotificationRequest(@NotBlank String leaseToken,
    @NotBlank @Size(max = 30) String failureDisposition,
    @Size(max = 500) String safeError) {}

record NotificationIdempotencyView(long id, String state, String payloadHash,
    String workerId, Instant leaseUntil, int attempts, String providerMessageId,
    Instant createdAt, Instant updatedAt) {}

record NotificationClaim(long requestId, String leaseToken,
    Instant leaseUntil, String state) {}

@Repository
class NotificationIdempotencyRepository {
    private final JdbcTemplate jdbc;

    NotificationIdempotencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    NotificationIdempotencyView register(String keyHash, String payloadHash,
            String recipient, String subject, String body) {
        jdbc.update("""
            INSERT INTO sb_notification_idempotency
              (idempotency_key_hash,payload_hash,recipient,subject,body,state,
               attempts,created_at,updated_at)
            VALUES (?,?,?,?,?,'PENDING',0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            ON CONFLICT (idempotency_key_hash) DO NOTHING
            """, keyHash, payloadHash, recipient, subject, body);
        List<NotificationIdempotencyView> rows = jdbc.query("""
            SELECT id,state,payload_hash,worker_id,lease_until,attempts,
                   provider_message_id,created_at,updated_at
            FROM sb_notification_idempotency WHERE idempotency_key_hash=?
            """, (rs, row) -> map(rs), keyHash);
        if (rows.isEmpty()) throw new IllegalStateException("Registration could not be read.");
        return rows.get(0);
    }

    @Transactional
    NotificationClaim claim(long id, String workerId, String token, int leaseSeconds) {
        List<NotificationClaim> rows = jdbc.query("""
            UPDATE sb_notification_idempotency
            SET state='PROCESSING',worker_id=?,lease_token=?,
                lease_until=CURRENT_TIMESTAMP + (? * INTERVAL '1 second'),
                attempts=attempts+1,updated_at=CURRENT_TIMESTAMP
            WHERE id=? AND (
              state='PENDING' OR
              (state='PROCESSING' AND lease_until < CURRENT_TIMESTAMP)
            )
            RETURNING id,lease_token,lease_until,state
            """, (rs, row) -> new NotificationClaim(rs.getLong("id"),
                rs.getString("lease_token"), rs.getTimestamp("lease_until").toInstant(),
                rs.getString("state")), workerId, token, leaseSeconds, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    boolean complete(long id, String token, String providerMessageId) {
        return jdbc.update("""
            UPDATE sb_notification_idempotency
            SET state='SENT',provider_message_id=?,lease_token=NULL,lease_until=NULL,
                updated_at=CURRENT_TIMESTAMP
            WHERE id=? AND state='PROCESSING' AND lease_token=?
            """, providerMessageId, id, token) == 1;
    }

    @Transactional
    boolean fail(long id, String token, String disposition, String safeError) {
        String nextState = "DEFINITE_FAILURE".equals(disposition)
            ? "FAILED" : "UNKNOWN";
        return jdbc.update("""
            UPDATE sb_notification_idempotency
            SET state=?,safe_error=?,lease_token=NULL,lease_until=NULL,
                updated_at=CURRENT_TIMESTAMP
            WHERE id=? AND state='PROCESSING' AND lease_token=?
            """, nextState, safeError, id, token) == 1;
    }

    NotificationIdempotencyView find(long id) {
        List<NotificationIdempotencyView> rows = jdbc.query("""
            SELECT id,state,payload_hash,worker_id,lease_until,attempts,
                   provider_message_id,created_at,updated_at
            FROM sb_notification_idempotency WHERE id=?
            """, (rs, row) -> map(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<NotificationIdempotencyView> list(int limit) {
        return jdbc.query("""
            SELECT id,state,payload_hash,worker_id,lease_until,attempts,
                   provider_message_id,created_at,updated_at
            FROM sb_notification_idempotency
            ORDER BY created_at DESC,id DESC LIMIT ?
            """, (rs, row) -> map(rs), limit);
    }

    private static NotificationIdempotencyView map(ResultSet rs) throws SQLException {
        Timestamp lease = rs.getTimestamp("lease_until");
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        return new NotificationIdempotencyView(rs.getLong("id"), rs.getString("state"),
            rs.getString("payload_hash"), rs.getString("worker_id"),
            lease == null ? null : lease.toInstant(), rs.getInt("attempts"),
            rs.getString("provider_message_id"),
            created == null ? null : created.toInstant(),
            updated == null ? null : updated.toInstant());
    }
}

@Service
class NotificationIdempotencyService {
    private final NotificationIdempotencyRepository repository;

    NotificationIdempotencyService(NotificationIdempotencyRepository repository) {
        this.repository = repository;
    }

    NotificationIdempotencyView register(RegisterNotificationRequest request) {
        String keyHash = sha256(request.idempotencyKey());
        String payloadHash = sha256(request.recipient() + "\n"
            + request.subject() + "\n" + request.body());
        NotificationIdempotencyView existing = repository.register(keyHash,
            payloadHash, request.recipient(), request.subject(), request.body());
        if (!existing.payloadHash().equals(payloadHash)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Idempotency key was already used with a different payload.");
        }
        return existing;
    }

    NotificationClaim claim(long id, ClaimNotificationRequest request) {
        String worker = clean(request.workerId() == null ? "worker" : request.workerId(), 100);
        int lease = request.leaseSeconds() == null ? 60
            : Math.max(10, Math.min(request.leaseSeconds(), 600));
        NotificationClaim claim = repository.claim(id, worker,
            UUID.randomUUID().toString(), lease);
        if (claim == null) throw new ResponseStatusException(HttpStatus.CONFLICT,
            "Request is not claimable; it may be active, completed, failed, or ambiguous.");
        return claim;
    }

    NotificationIdempotencyView complete(long id, CompleteNotificationRequest request) {
        if (!repository.complete(id, request.leaseToken(),
                clean(request.providerMessageId(), 160))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Lease token is stale or request is no longer processing.");
        }
        return require(id);
    }

    NotificationIdempotencyView fail(long id, FailNotificationRequest request) {
        String disposition = request.failureDisposition();
        if (!"DEFINITE_FAILURE".equals(disposition)
                && !"AMBIGUOUS".equals(disposition)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "failureDisposition must be DEFINITE_FAILURE or AMBIGUOUS.");
        }
        if (!repository.fail(id, request.leaseToken(), disposition,
                sanitize(request.safeError()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Lease token is stale or request is no longer processing.");
        }
        return require(id);
    }

    NotificationIdempotencyView require(long id) {
        NotificationIdempotencyView view = repository.find(id);
        if (view == null) throw new ResponseStatusException(
            HttpStatus.NOT_FOUND, "Notification request not found.");
        return view;
    }

    List<NotificationIdempotencyView> list(int limit) {
        return repository.list(Math.max(1, Math.min(limit, 500)));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable.", ex);
        }
    }

    private static String clean(String value, int max) {
        if (value == null) return null;
        String safe = value.replaceAll("[\\p{Cntrl}]", " ").trim();
        return safe.substring(0, Math.min(max, safe.length()));
    }

    private static String sanitize(String value) {
        if (value == null) return null;
        String safe = value.replaceAll("[\\r\\n\\t\\p{Cntrl}]", " ");
        safe = safe.replaceAll(
            "(?i)(password|passwd|token|secret|api[_-]?key)\\s*[:=]\\s*[^ ,;]+",
            "$1=[REDACTED]");
        safe = safe.replaceAll("(?i)bearer\\s+[a-z0-9._~+/-]+=*", "Bearer [REDACTED]");
        safe = safe.replaceAll(
            "\\b[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}\\b", "[EMAIL_REDACTED]");
        safe = safe.trim();
        return safe.substring(0, Math.min(500, safe.length()));
    }
}

@RestController
@RequestMapping("/api/notification-idempotency")
class NotificationIdempotencyController {
    private final NotificationIdempotencyService service;

    NotificationIdempotencyController(NotificationIdempotencyService service) {
        this.service = service;
    }

    @PostMapping("/requests")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.CREATED)
    NotificationIdempotencyView register(@Valid @RequestBody RegisterNotificationRequest request) {
        return service.register(request);
    }

    @GetMapping("/requests/{id}")
    NotificationIdempotencyView find(@PathVariable long id) {
        return service.require(id);
    }

    @GetMapping("/requests")
    List<NotificationIdempotencyView> list(
            @RequestParam(defaultValue = "100") int limit) {
        return service.list(limit);
    }

    @PostMapping("/requests/{id}/claim")
    NotificationClaim claim(@PathVariable long id,
            @RequestBody ClaimNotificationRequest request) {
        return service.claim(id, request);
    }

    @PostMapping("/requests/{id}/complete")
    NotificationIdempotencyView complete(@PathVariable long id,
            @Valid @RequestBody CompleteNotificationRequest request) {
        return service.complete(id, request);
    }

    @PostMapping("/requests/{id}/fail")
    NotificationIdempotencyView fail(@PathVariable long id,
            @Valid @RequestBody FailNotificationRequest request) {
        return service.fail(id, request);
    }
}

/*
 * PostgreSQL migration:
 *
 * CREATE TABLE IF NOT EXISTS sb_notification_idempotency (
 *   id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
 *   idempotency_key_hash CHAR(64) NOT NULL UNIQUE,
 *   payload_hash CHAR(64) NOT NULL,
 *   recipient VARCHAR(254) NOT NULL,
 *   subject VARCHAR(180) NOT NULL,
 *   body TEXT NOT NULL,
 *   state VARCHAR(24) NOT NULL CHECK (state IN
 *     ('PENDING','PROCESSING','SENT','FAILED','UNKNOWN')),
 *   worker_id VARCHAR(100),
 *   lease_token UUID,
 *   lease_until TIMESTAMPTZ,
 *   attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
 *   provider_message_id VARCHAR(160),
 *   safe_error VARCHAR(500),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 * CREATE INDEX IF NOT EXISTS idx_notification_idempotency_state_lease
 *   ON sb_notification_idempotency(state,lease_until);
 *
 * Recommended privilege separation:
 * - API registration role: INSERT/SELECT.
 * - Worker role: SELECT/UPDATE only on required columns or stored procedures.
 * - Deny DELETE to normal application roles; define retention policy separately.
 *
 * Operational requirements:
 * - A lease expiry allows recovery from a crashed worker, but an expired
 *   PROCESSING request may have been sent already. Reclaiming it can duplicate
 *   delivery. For strict safety, production workers must transition expired
 *   leases to UNKNOWN for reconciliation, or use a provider API with idempotency.
 * - This sample claim endpoint permits reclaiming expired PROCESSING rows;
 *   therefore it is suitable only when the worker can prove it had not started
 *   the external send. Otherwise change that branch to UNKNOWN and require
 *   operator reconciliation.
 * - The sample stores notification content. Encrypt sensitive content at rest,
 *   enforce retention, and consider storing a template reference instead.
 * - A SHA-256 hash of a low-entropy idempotency key can be guessed offline.
 *   Use high-entropy client-generated keys; use HMAC with a server secret if
 *   keys may be predictable.
 * - Never automatically retry UNKNOWN outcomes without provider reconciliation.
 * - This module coordinates state but does not itself send email. A trusted
 *   worker should load a claim, perform one send, and complete/fail with its
 *   lease token. Integrate provider attempt records with Program 243.
 */
