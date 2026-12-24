/*
 * Program 247: Spring Boot PostgreSQL Notification Delivery Dead Letter Queue.
 *
 * Java 17+, Spring Boot 3.x:
 *   spring-boot-starter-web, spring-boot-starter-jdbc,
 *   spring-boot-starter-security, spring-boot-starter-validation,
 *   PostgreSQL JDBC driver.
 *
 * Existing authentication table: sb_users(username,password_hash).
 *
 * APIs (HTTP Basic authenticated):
 *   POST /api/notification-dlq/items
 *   GET  /api/notification-dlq/items?status=OPEN&limit=100
 *   GET  /api/notification-dlq/items/{id}
 *   POST /api/notification-dlq/items/{id}/review
 *   POST /api/notification-dlq/items/{id}/replay-claim
 *   POST /api/notification-dlq/items/{id}/replay-result
 *
 * Migration SQL is included below. The DLQ is an operational quarantine:
 * it does not send email itself. A trusted worker must integrate the replay
 * claim/result operations with the notification dispatcher.
 *
 * Safety model:
 * - Replays require an explicit operator review and approval.
 * - Replay claims are atomic and use lease tokens.
 * - UNKNOWN outcomes cannot be replayed until reconciled.
 * - A replay is limited by a configurable per-item maximum.
 * - Replay requests preserve the original idempotency key.
 * - Never automatically replay a message after an ambiguous SMTP result.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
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

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@SpringBootApplication
public class JDBCFunctionSpringBootNotificationDeliveryDeadLetterQueueManagerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationDeliveryDeadLetterQueueManagerDemo.class,
            args);
    }
}

@org.springframework.context.annotation.Configuration
class NotificationDlqSecurityConfiguration {
    @Bean
    UserDetailsService notificationDlqUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                "SELECT password_hash FROM sb_users WHERE username=?",
                (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                .authorities("NOTIFICATION_DLQ_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain notificationDlqSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/api/notification-dlq/**").authenticated())
            .httpBasic(Customizer.withDefaults()).build();
    }
}

record CreateDlqItemRequest(@Positive long sourceDispatchEventId,
    @NotBlank @Size(max = 64) String idempotencyKeyHash,
    @NotBlank @Pattern(regexp = "^(DEFINITE_FAILURE|RECONCILED_NOT_SENT)$")
    String failureDisposition,
    @NotBlank @Size(max = 80) String failureCategory,
    @Size(max = 500) String safeError,
    @NotBlank @Size(max = 100) String sourceSystem) {}

record ReviewDlqItemRequest(@NotBlank @Pattern(regexp = "^(APPROVE|REJECT|RECONCILE_SENT|RECONCILE_NOT_SENT)$")
    String decision, @NotBlank @Size(max = 100) String reviewedBy,
    @Size(max = 500) String notes) {}

record ClaimDlqReplayRequest(@NotBlank @Size(max = 100) String workerId,
    Integer leaseSeconds) {}

record DlqReplayResultRequest(@NotBlank String leaseToken,
    @NotBlank @Pattern(regexp = "^(SENT|DEFINITE_FAILURE|AMBIGUOUS)$") String outcome,
    @Size(max = 160) String providerMessageId, @Size(max = 500) String safeError) {}

record DlqItemView(long id, long sourceDispatchEventId, String idempotencyKeyHash,
    String status, String failureCategory, String safeError, int replayCount,
    int maxReplays, String reviewDecision, String reviewedBy, String reviewNotes,
    String leaseOwner, Instant leaseUntil, Instant createdAt, Instant updatedAt) {}

record DlqReplayClaim(long itemId, String leaseToken, Instant leaseUntil,
    int replayNumber, String idempotencyKeyHash) {}

@Repository
class NotificationDlqRepository {
    private final JdbcTemplate jdbc;

    NotificationDlqRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    DlqItemView create(CreateDlqItemRequest request, String safeError) {
        jdbc.update("""
            INSERT INTO sb_notification_dead_letter_queue
              (source_dispatch_event_id,idempotency_key_hash,status,
               failure_category,safe_error,replay_count,max_replays,
               created_at,updated_at)
            VALUES (?,?, 'OPEN', ?, ?,0,3,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            ON CONFLICT (source_dispatch_event_id) DO NOTHING
            """, request.sourceDispatchEventId(), request.idempotencyKeyHash(),
            request.failureCategory(), safeError);
        return findBySource(request.sourceDispatchEventId());
    }

    DlqItemView findBySource(long sourceId) {
        List<DlqItemView> rows = jdbc.query("""
            SELECT * FROM sb_notification_dead_letter_queue
            WHERE source_dispatch_event_id=?
            """, (rs, row) -> map(rs), sourceId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    DlqItemView find(long id) {
        List<DlqItemView> rows = jdbc.query("""
            SELECT * FROM sb_notification_dead_letter_queue WHERE id=?
            """, (rs, row) -> map(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<DlqItemView> list(String status, int limit) {
        if (status == null) {
            return jdbc.query("""
                SELECT * FROM sb_notification_dead_letter_queue
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> map(rs), limit);
        }
        return jdbc.query("""
            SELECT * FROM sb_notification_dead_letter_queue
            WHERE status=? ORDER BY created_at DESC,id DESC LIMIT ?
            """, (rs, row) -> map(rs), status, limit);
    }

    @Transactional
    DlqItemView review(long id, String decision, String reviewer, String notes) {
        String newStatus = switch (decision) {
            case "APPROVE" -> "APPROVED";
            case "REJECT" -> "REJECTED";
            case "RECONCILE_SENT" -> "RESOLVED_SENT";
            case "RECONCILE_NOT_SENT" -> "OPEN";
            default -> throw new IllegalArgumentException("Unsupported review decision.");
        };
        int changed = jdbc.update("""
            UPDATE sb_notification_dead_letter_queue
            SET status=?,review_decision=?,reviewed_by=?,review_notes=?,
                reviewed_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,
                lease_token=NULL,lease_owner=NULL,lease_until=NULL
            WHERE id=? AND status IN ('OPEN','UNKNOWN','APPROVED','REJECTED')
            """, newStatus, decision, reviewer, notes, id);
        if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT,
            "Item is not in a reviewable state.");
        return find(id);
    }

    @Transactional
    DlqReplayClaim claim(long id, String worker, String token, int leaseSeconds) {
        List<DlqReplayClaim> rows = jdbc.query("""
            UPDATE sb_notification_dead_letter_queue
            SET status='REPLAYING',lease_owner=?,lease_token=?,
                lease_until=CURRENT_TIMESTAMP + (? * INTERVAL '1 second'),
                replay_count=replay_count+1,updated_at=CURRENT_TIMESTAMP
            WHERE id=? AND status='APPROVED' AND replay_count < max_replays
            RETURNING id,lease_token,lease_until,replay_count,idempotency_key_hash
            """, (rs, row) -> new DlqReplayClaim(rs.getLong("id"),
                rs.getString("lease_token"), rs.getTimestamp("lease_until").toInstant(),
                rs.getInt("replay_count"), rs.getString("idempotency_key_hash")),
            worker, token, leaseSeconds, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    DlqItemView finishReplay(long id, String token, String outcome,
            String providerMessageId, String safeError) {
        String status = switch (outcome) {
            case "SENT" -> "RESOLVED_SENT";
            case "DEFINITE_FAILURE" -> "OPEN";
            case "AMBIGUOUS" -> "UNKNOWN";
            default -> throw new IllegalArgumentException("Unsupported replay outcome.");
        };
        int changed = jdbc.update("""
            UPDATE sb_notification_dead_letter_queue
            SET status=?,last_provider_message_id=?,safe_error=?,
                lease_token=NULL,lease_owner=NULL,lease_until=NULL,
                updated_at=CURRENT_TIMESTAMP
            WHERE id=? AND status='REPLAYING' AND lease_token=?
            """, status, providerMessageId, safeError, id, token);
        if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT,
            "Replay lease is stale or item is no longer replaying.");
        return find(id);
    }

    private static DlqItemView map(ResultSet rs) throws SQLException {
        return new DlqItemView(rs.getLong("id"),
            rs.getLong("source_dispatch_event_id"),
            rs.getString("idempotency_key_hash"), rs.getString("status"),
            rs.getString("failure_category"), rs.getString("safe_error"),
            rs.getInt("replay_count"), rs.getInt("max_replays"),
            rs.getString("review_decision"), rs.getString("reviewed_by"),
            rs.getString("review_notes"), rs.getString("lease_owner"),
            instant(rs, "lease_until"), instant(rs, "created_at"),
            instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }
}

@Service
class NotificationDlqService {
    private final NotificationDlqRepository repository;

    NotificationDlqService(NotificationDlqRepository repository) {
        this.repository = repository;
    }

    DlqItemView create(CreateDlqItemRequest request) {
        if (!request.idempotencyKeyHash().matches("(?i)^[a-f0-9]{64}$")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "idempotencyKeyHash must be a SHA-256 hex digest.");
        }
        String disposition = request.failureDisposition();
        if (!"DEFINITE_FAILURE".equals(disposition)
                && !"RECONCILED_NOT_SENT".equals(disposition)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Only definite failures or reconciled-not-sent events can enter the replayable queue.");
        }
        DlqItemView item = repository.create(request, sanitize(request.safeError()));
        if (item == null) throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
            "Could not create or retrieve DLQ item.");
        return item;
    }

    DlqItemView find(long id) {
        DlqItemView item = repository.find(id);
        if (item == null) throw new ResponseStatusException(
            HttpStatus.NOT_FOUND, "DLQ item not found.");
        return item;
    }

    List<DlqItemView> list(String status, int limit) {
        String normalized = status == null ? null : status.toUpperCase(Locale.ROOT);
        if (normalized != null && !List.of("OPEN","APPROVED","REJECTED",
                "REPLAYING","UNKNOWN","RESOLVED_SENT").contains(normalized)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Unsupported DLQ status.");
        }
        return repository.list(normalized, Math.max(1, Math.min(limit, 500)));
    }

    DlqItemView review(long id, ReviewDlqItemRequest request) {
        String decision = request.decision().toUpperCase(Locale.ROOT);
        if (!List.of("APPROVE","REJECT","RECONCILE_SENT",
                "RECONCILE_NOT_SENT").contains(decision)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Unsupported review decision.");
        }
        return repository.review(id, decision, clean(request.reviewedBy(), 100),
            sanitize(request.notes()));
    }

    DlqReplayClaim claim(long id, ClaimDlqReplayRequest request) {
        int seconds = request.leaseSeconds() == null ? 90
            : Math.max(10, Math.min(request.leaseSeconds(), 600));
        DlqReplayClaim claim = repository.claim(id,
            clean(request.workerId(), 100), UUID.randomUUID().toString(), seconds);
        if (claim == null) throw new ResponseStatusException(HttpStatus.CONFLICT,
            "Item is not approved, is already claimed, or has reached its replay limit.");
        return claim;
    }

    DlqItemView finish(long id, DlqReplayResultRequest request) {
        return repository.finishReplay(id, request.leaseToken(),
            request.outcome(), clean(request.providerMessageId(), 160),
            sanitize(request.safeError()));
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
            "(?i)(password|passwd|token|secret|api[_-]?key|authorization)\\s*[:=]\\s*[^ ,;]+",
            "$1=[REDACTED]");
        safe = safe.replaceAll("(?i)bearer\\s+[a-z0-9._~+/-]+=*", "Bearer [REDACTED]");
        safe = safe.replaceAll(
            "\\b[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}\\b", "[EMAIL_REDACTED]");
        safe = safe.trim();
        return safe.substring(0, Math.min(500, safe.length()));
    }
}

@RestController
@RequestMapping("/api/notification-dlq")
class NotificationDlqController {
    private final NotificationDlqService service;

    NotificationDlqController(NotificationDlqService service) {
        this.service = service;
    }

    @PostMapping("/items")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.CREATED)
    DlqItemView create(@Valid @RequestBody CreateDlqItemRequest request) {
        return service.create(request);
    }

    @GetMapping("/items")
    List<DlqItemView> list(@RequestParam(required = false) String status,
            @RequestParam(defaultValue = "100") int limit) {
        return service.list(status, limit);
    }

    @GetMapping("/items/{id}")
    DlqItemView find(@PathVariable long id) {
        return service.find(id);
    }

    @PostMapping("/items/{id}/review")
    DlqItemView review(@PathVariable long id,
            @Valid @RequestBody ReviewDlqItemRequest request) {
        return service.review(id, request);
    }

    @PostMapping("/items/{id}/replay-claim")
    DlqReplayClaim claim(@PathVariable long id,
            @Valid @RequestBody ClaimDlqReplayRequest request) {
        return service.claim(id, request);
    }

    @PostMapping("/items/{id}/replay-result")
    DlqItemView finish(@PathVariable long id,
            @Valid @RequestBody DlqReplayResultRequest request) {
        return service.finish(id, request);
    }
}

/*
 * PostgreSQL migration:
 *
 * CREATE TABLE IF NOT EXISTS sb_notification_dead_letter_queue (
 *   id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
 *   source_dispatch_event_id BIGINT NOT NULL UNIQUE,
 *   idempotency_key_hash CHAR(64) NOT NULL,
 *   status VARCHAR(24) NOT NULL CHECK (status IN
 *     ('OPEN','APPROVED','REJECTED','REPLAYING','UNKNOWN','RESOLVED_SENT')),
 *   failure_category VARCHAR(80) NOT NULL,
 *   safe_error VARCHAR(500),
 *   replay_count INTEGER NOT NULL DEFAULT 0 CHECK (replay_count >= 0),
 *   max_replays INTEGER NOT NULL DEFAULT 3 CHECK (max_replays BETWEEN 1 AND 10),
 *   review_decision VARCHAR(32),
 *   reviewed_by VARCHAR(100),
 *   review_notes VARCHAR(500),
 *   reviewed_at TIMESTAMPTZ,
 *   lease_owner VARCHAR(100),
 *   lease_token UUID,
 *   lease_until TIMESTAMPTZ,
 *   last_provider_message_id VARCHAR(160),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 * CREATE INDEX IF NOT EXISTS idx_notification_dlq_status_created
 *   ON sb_notification_dead_letter_queue(status,created_at DESC);
 * CREATE INDEX IF NOT EXISTS idx_notification_dlq_lease
 *   ON sb_notification_dead_letter_queue(status,lease_until);
 *
 * Integration guidance:
 * - Insert into the DLQ only after a definitive non-delivery result, or after
 *   reconciliation proves that the message was not sent.
 * - Never put UNKNOWN outcomes into the automatically replayable path.
 * - Replay worker must reuse the original logical idempotency key and consult
 *   Program 246's idempotency store before attempting an external send.
 * - A crash after provider acceptance but before recording SENT remains an
 *   ambiguous outcome; reconcile with provider logs/API before replaying.
 * - The API stores only a key hash; the trusted worker must resolve the
 *   original notification payload from a protected source system.
 * - Add role-level authorization so only designated operators can approve,
 *   reconcile, or claim replay work. HTTP Basic authentication alone is not
 *   sufficient for production authorization.
 * - Configure retention, encryption, audit export, and alerting according to
 *   operational and regulatory requirements.
 */
