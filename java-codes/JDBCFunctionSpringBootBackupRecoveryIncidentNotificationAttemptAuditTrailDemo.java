/*
 * Program 243: Spring Boot PostgreSQL Backup Recovery Incident Notification
 * Attempt Audit Trail
 *
 * Java 17+, Spring Boot 3.x:
 *   spring-boot-starter-web, spring-boot-starter-jdbc,
 *   spring-boot-starter-security, spring-boot-starter-validation,
 *   PostgreSQL JDBC driver.
 *
 * This module provides an append-only attempt ledger and read APIs. To capture
 * real SMTP outcomes, inject NotificationAttemptAuditService into Program 241's
 * DispatchWorkerService and call recordAttempt(...) once per send attempt.
 * Do not infer an attempt from the mutable dispatch-event row.
 *
 * APIs (HTTP Basic authenticated):
 *   POST /api/recovery-notification-attempts
 *   GET  /api/recovery-notification-attempts?eventId=123&limit=100
 *   GET  /api/recovery-notification-attempts/{attemptId}
 *   GET  /api/recovery-notification-attempts/events/{eventId}/history
 *   GET  /api/recovery-notification-attempts/summary?days=30
 *
 * Existing tables:
 *   sb_users(username,password_hash)
 *   sb_recovery_escalation_dispatch_events(id,incident_id,instance_id,
 *     level_number,target_role,target_username,status,attempt_count,created_at)
 *
 * Apply the migration SQL below before using this module.
 *
 * Security and audit guarantees:
 *   - The ledger is insert-only at the application layer.
 *   - Database privileges should deny UPDATE and DELETE to the app role.
 *   - Error summaries are normalized, redacted, and length-bounded.
 *   - Recipient addresses are not copied into the ledger; use recipient
 *     identifiers or a one-way hash if correlation is necessary.
 *   - Provider response metadata is limited to a provider message identifier
 *     and coarse response category; never store raw SMTP transcripts.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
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
import java.util.Set;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryIncidentNotificationAttemptAuditTrailDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryIncidentNotificationAttemptAuditTrailDemo.class,
                args);
    }
}

@org.springframework.context.annotation.Configuration
class NotificationAttemptAuditSecurityConfiguration {
    @Bean
    UserDetailsService notificationAttemptAuditUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("NOTIFICATION_AUDIT_VIEWER").build();
        };
    }

    @Bean
    SecurityFilterChain notificationAttemptAuditSecurity(HttpSecurity http)
            throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-notification-attempts/**")
                        .authenticated())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record RecordNotificationAttemptRequest(
        @jakarta.validation.constraints.Positive long dispatchEventId,
        @NotBlank @Pattern(regexp = "^(SENT|FAILED)$") String outcome,
        @NotBlank @Pattern(regexp = "^(SMTP|EMAIL|OTHER)$") String channel,
        @Size(max = 80) String provider,
        @Size(max = 160) String providerMessageId,
        @Size(max = 80) String responseCategory,
        @Size(max = 1000) String errorSummary,
        @Size(max = 80) String workerId) {}

record NotificationAttemptView(long id, long dispatchEventId, long incidentId,
        int attemptNumber, String outcome, String channel, String provider,
        String providerMessageId, String responseCategory, String errorSummary,
        String workerId, Instant attemptedAt) {}

record NotificationAttemptSummary(int windowDays, long totalAttempts,
        long successfulAttempts, long failedAttempts, long distinctEvents,
        long retriedEvents, Instant generatedAt) {}

@Repository
class NotificationAttemptAuditRepository {
    private final JdbcTemplate jdbc;

    NotificationAttemptAuditRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    NotificationAttemptView insert(long eventId, String outcome, String channel,
            String provider, String providerMessageId, String responseCategory,
            String errorSummary, String workerId) {
        return jdbc.queryForObject("""
                INSERT INTO sb_recovery_notification_attempt_audit
                  (dispatch_event_id,incident_id,attempt_number,outcome,channel,
                   provider,provider_message_id,response_category,error_summary,
                   worker_id,attempted_at)
                SELECT e.id,e.incident_id,
                       COALESCE((SELECT MAX(a.attempt_number)+1
                         FROM sb_recovery_notification_attempt_audit a
                         WHERE a.dispatch_event_id=e.id),1),
                       ?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP
                FROM sb_recovery_escalation_dispatch_events e
                WHERE e.id=?
                RETURNING id,dispatch_event_id,incident_id,attempt_number,outcome,
                          channel,provider,provider_message_id,response_category,
                          error_summary,worker_id,attempted_at
                """, (rs, row) -> map(rs), outcome, channel, provider,
                providerMessageId, responseCategory, errorSummary, workerId, eventId);
    }

    List<NotificationAttemptView> list(Long eventId, int limit) {
        if (eventId == null) {
            return jdbc.query("""
                    SELECT id,dispatch_event_id,incident_id,attempt_number,outcome,
                           channel,provider,provider_message_id,response_category,
                           error_summary,worker_id,attempted_at
                    FROM sb_recovery_notification_attempt_audit
                    ORDER BY attempted_at DESC,id DESC LIMIT ?
                    """, (rs, row) -> map(rs), limit);
        }
        return jdbc.query("""
                SELECT id,dispatch_event_id,incident_id,attempt_number,outcome,
                       channel,provider,provider_message_id,response_category,
                       error_summary,worker_id,attempted_at
                FROM sb_recovery_notification_attempt_audit
                WHERE dispatch_event_id=?
                ORDER BY attempt_number,id LIMIT ?
                """, (rs, row) -> map(rs), eventId, limit);
    }

    NotificationAttemptView find(long id) {
        List<NotificationAttemptView> rows = jdbc.query("""
                SELECT id,dispatch_event_id,incident_id,attempt_number,outcome,
                       channel,provider,provider_message_id,response_category,
                       error_summary,worker_id,attempted_at
                FROM sb_recovery_notification_attempt_audit WHERE id=?
                """, (rs, row) -> map(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    NotificationAttemptSummary summary(int days) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS total_attempts,
                  COUNT(*) FILTER (WHERE outcome='SENT') AS successful_attempts,
                  COUNT(*) FILTER (WHERE outcome='FAILED') AS failed_attempts,
                  COUNT(DISTINCT dispatch_event_id) AS distinct_events,
                  COUNT(DISTINCT dispatch_event_id)
                    FILTER (WHERE attempt_number>1) AS retried_events
                FROM sb_recovery_notification_attempt_audit
                WHERE attempted_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                """, (rs, row) -> new NotificationAttemptSummary(days,
                rs.getLong("total_attempts"), rs.getLong("successful_attempts"),
                rs.getLong("failed_attempts"), rs.getLong("distinct_events"),
                rs.getLong("retried_events"), Instant.now()), days);
    }

    private static NotificationAttemptView map(ResultSet rs) throws SQLException {
        Timestamp attempted = rs.getTimestamp("attempted_at");
        return new NotificationAttemptView(rs.getLong("id"),
                rs.getLong("dispatch_event_id"), rs.getLong("incident_id"),
                rs.getInt("attempt_number"), rs.getString("outcome"),
                rs.getString("channel"), rs.getString("provider"),
                rs.getString("provider_message_id"), rs.getString("response_category"),
                rs.getString("error_summary"), rs.getString("worker_id"),
                attempted == null ? null : attempted.toInstant());
    }
}

@Service
class NotificationAttemptAuditService {
    private static final Set<String> OUTCOMES = Set.of("SENT", "FAILED");
    private static final Set<String> CHANNELS = Set.of("SMTP", "EMAIL", "OTHER");
    private final NotificationAttemptAuditRepository repository;

    NotificationAttemptAuditService(NotificationAttemptAuditRepository repository) {
        this.repository = repository;
    }

    @Transactional
    NotificationAttemptView recordAttempt(RecordNotificationAttemptRequest request) {
        String outcome = request.outcome().toUpperCase(Locale.ROOT);
        String channel = request.channel().toUpperCase(Locale.ROOT);
        if (!OUTCOMES.contains(outcome) || !CHANNELS.contains(channel)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported attempt outcome or channel.");
        }
        return repository.insert(request.dispatchEventId(), outcome, channel,
                clean(request.provider(), 80), clean(request.providerMessageId(), 160),
                clean(request.responseCategory(), 80),
                sanitizeError(request.errorSummary()), clean(request.workerId(), 80));
    }

    List<NotificationAttemptView> list(Long eventId, int limit) {
        if (eventId != null && eventId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "eventId must be positive.");
        }
        return repository.list(eventId, Math.max(1, Math.min(limit, 500)));
    }

    NotificationAttemptView find(long id) {
        NotificationAttemptView view = repository.find(id);
        if (view == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Attempt audit record not found.");
        return view;
    }

    NotificationAttemptSummary summary(int days) {
        if (days < 1 || days > 365) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "days must be between 1 and 365.");
        }
        return repository.summary(days);
    }

    private static String clean(String value, int max) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.replaceAll("[\\p{Cntrl}]", " ").trim();
        return normalized.substring(0, Math.min(max, normalized.length()));
    }

    private static String sanitizeError(String value) {
        if (value == null || value.isBlank()) return null;
        String safe = value.replaceAll("[\\r\\n\\t\\p{Cntrl}]", " ");
        safe = safe.replaceAll(
                "(?i)(password|passwd|token|secret|api[_-]?key|authorization)\\s*[:=]\\s*[^ ,;]+",
                "$1=[REDACTED]");
        safe = safe.replaceAll("(?i)bearer\\s+[a-z0-9._~+/-]+=*", "Bearer [REDACTED]");
        safe = safe.replaceAll("\\b[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}\\b",
                "[EMAIL_REDACTED]");
        safe = safe.trim();
        return safe.substring(0, Math.min(500, safe.length()));
    }
}

@RestController
@RequestMapping("/api/recovery-notification-attempts")
class NotificationAttemptAuditController {
    private final NotificationAttemptAuditService service;

    NotificationAttemptAuditController(NotificationAttemptAuditService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    NotificationAttemptView record(
            @Valid @RequestBody RecordNotificationAttemptRequest request) {
        return service.recordAttempt(request);
    }

    @GetMapping
    List<NotificationAttemptView> list(
            @RequestParam(required = false) Long eventId,
            @RequestParam(defaultValue = "100") int limit) {
        return service.list(eventId, limit);
    }

    @GetMapping("/{attemptId}")
    NotificationAttemptView find(@PathVariable long attemptId) {
        return service.find(attemptId);
    }

    @GetMapping("/events/{eventId}/history")
    List<NotificationAttemptView> history(@PathVariable long eventId) {
        return service.list(eventId, 500);
    }

    @GetMapping("/summary")
    NotificationAttemptSummary summary(
            @RequestParam(defaultValue = "30") int days) {
        return service.summary(days);
    }
}

/*
 * PostgreSQL migration:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_notification_attempt_audit (
 *   id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
 *   dispatch_event_id BIGINT NOT NULL
 *     REFERENCES sb_recovery_escalation_dispatch_events(id),
 *   incident_id BIGINT NOT NULL,
 *   attempt_number INTEGER NOT NULL CHECK (attempt_number > 0),
 *   outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('SENT','FAILED')),
 *   channel VARCHAR(16) NOT NULL CHECK (channel IN ('SMTP','EMAIL','OTHER')),
 *   provider VARCHAR(80),
 *   provider_message_id VARCHAR(160),
 *   response_category VARCHAR(80),
 *   error_summary VARCHAR(500),
 *   worker_id VARCHAR(80),
 *   attempted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   CONSTRAINT uq_notification_attempt_event_number
 *     UNIQUE(dispatch_event_id,attempt_number)
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_notification_attempt_event_history
 *   ON sb_recovery_notification_attempt_audit(dispatch_event_id,attempt_number);
 * CREATE INDEX IF NOT EXISTS idx_notification_attempt_time
 *   ON sb_recovery_notification_attempt_audit(attempted_at);
 *
 * -- Recommended: run using a separate application role. The role should have
 * -- INSERT and SELECT only, never UPDATE or DELETE on the audit table.
 * -- GRANT SELECT, INSERT ON sb_recovery_notification_attempt_audit TO app_role;
 * -- GRANT USAGE, SELECT ON SEQUENCE
 * --   sb_recovery_notification_attempt_audit_id_seq TO app_role;
 *
 * Program 241 integration (inside DispatchWorkerService):
 *
 *   Inject NotificationAttemptAuditService auditService.
 *   Immediately after mailSender.send(message) returns:
 *     auditService.recordAttempt(new RecordNotificationAttemptRequest(
 *       event.id(), "SENT", "SMTP", "configured-smtp-provider",
 *       null, "ACCEPTED_BY_SMTP", null, workerId));
 *   In the catch block:
 *     auditService.recordAttempt(new RecordNotificationAttemptRequest(
 *       event.id(), "FAILED", "SMTP", "configured-smtp-provider",
 *       null, classify(ex), ex.getMessage(), workerId));
 *
 * IMPORTANT:
 * - The integration calls above are illustrative; add the dependency to
 *   Program 241 and ensure audit persistence failure is handled separately
 *   from SMTP delivery outcome. Never turn a successful SMTP send into a
 *   second send solely because the audit insert failed.
 * - For reliable decoupling, write attempt facts to a local transactional
 *   outbox and persist asynchronously; this demo keeps the API simple.
 * - Concurrent attempts for the same dispatch event can race on
 *   MAX(attempt_number)+1. The unique constraint prevents duplicates, but a
 *   production worker should allocate attempt numbers atomically using a
 *   counter row or derive them from the dispatch claim sequence.
 * - POST is an internal trusted-worker endpoint in this demo. Production
 *   deployments should use a dedicated worker identity, authorization scope,
 *   request signing or mTLS, rate limits, and idempotency keys.
 * - This audit ledger is append-only by convention and DB grants, not by
 *   application code alone. Add immutable triggers and retention controls
 *   where required by compliance policy.
 */
