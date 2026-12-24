/*
 * Program 241: Spring Boot PostgreSQL Backup Recovery Incident Notification Dispatch Worker
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web, spring-boot-starter-jdbc,
 *   spring-boot-starter-security, spring-boot-starter-validation,
 *   spring-boot-starter-mail, PostgreSQL JDBC driver.
 *
 * Configuration:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.mail.host=${SMTP_HOST}
 *   spring.mail.port=${SMTP_PORT:587}
 *   spring.mail.username=${SMTP_USER}
 *   spring.mail.password=${SMTP_PASSWORD}
 *   spring.mail.properties.mail.smtp.auth=true
 *   spring.mail.properties.mail.smtp.starttls.enable=true
 *   app.escalation-dispatch.enabled=true
 *   app.escalation-dispatch.fixed-delay-ms=15000
 *   app.escalation-dispatch.batch-size=25
 *   app.escalation-dispatch.max-attempts=6
 *   app.escalation-dispatch.initial-backoff-seconds=30
 *   app.escalation-dispatch.max-backoff-seconds=3600
 *   app.escalation-dispatch.lease-seconds=120
 *   app.escalation-dispatch.from-address=backup-alerts@example.com
 *   app.escalation-dispatch.fallback-email=ops@example.com
 *
 * HTTP Basic authenticated APIs:
 *   POST /api/recovery-escalation-dispatch/run
 *   GET  /api/recovery-escalation-dispatch/events?status=FAILED&limit=100
 *   GET  /api/recovery-escalation-dispatch/events/{id}
 *   POST /api/recovery-escalation-dispatch/events/{id}/retry
 *
 * Existing tables:
 *   sb_users(username,password_hash)
 *   sb_recovery_incidents(id,priority,status,owner_username,created_at)
 *   sb_recovery_escalation_instances(id,incident_id,priority,status,...)
 *   sb_recovery_escalation_dispatch_events(id,instance_id,incident_id,
 *     level_number,target_role,target_username,status,created_at)
 *
 * Apply the migration SQL below before starting this worker.
 *
 * Delivery model:
 *   - Claims events with SELECT ... FOR UPDATE SKIP LOCKED and a lease token.
 *   - Sends outside the claim transaction; each completion update must present
 *     the lease token, preventing stale workers from overwriting newer claims.
 *   - Uses bounded exponential retry and a maximum attempt count.
 *   - Supports per-user email addresses via a verified directory table, with
 *     a configured fallback recipient when no mapping exists.
 *   - Delivery is at-least-once. SMTP can accept a message while the client
 *     times out, so retries may result in duplicate emails.
 */

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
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
import java.util.UUID;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(DispatchWorkerProperties.class)
public class JDBCFunctionSpringBootBackupRecoveryIncidentNotificationDispatchWorkerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryIncidentNotificationDispatchWorkerDemo.class,
                args);
    }
}

@ConfigurationProperties(prefix = "app.escalation-dispatch")
record DispatchWorkerProperties(boolean enabled, long fixedDelayMs, int batchSize,
        int maxAttempts, long initialBackoffSeconds, long maxBackoffSeconds,
        long leaseSeconds, String fromAddress, String fallbackEmail) {}

@Configuration
class DispatchWorkerSecurityConfiguration {
    @Bean
    UserDetailsService dispatchWorkerUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("ESCALATION_DISPATCH_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain dispatchWorkerSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-escalation-dispatch/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record ClaimedDispatch(long id, long incidentId, long instanceId, int levelNumber,
        String targetRole, String targetUsername, String leaseToken,
        int attemptCount) {}

record DispatchEventView(long id, long incidentId, long instanceId, int levelNumber,
        String targetRole, String targetUsername, String status, int attemptCount,
        Instant createdAt, Instant nextAttemptAt, Instant deliveredAt,
        String lastError) {}

record DispatchRunResult(int claimed, int delivered, int retryScheduled,
        int permanentlyFailed, Instant completedAt) {}

@Repository
class DispatchWorkerRepository {
    private final JdbcTemplate jdbc;

    DispatchWorkerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    List<ClaimedDispatch> claimBatch(int limit, long leaseSeconds) {
        String token = UUID.randomUUID().toString();
        return jdbc.query("""
                WITH picked AS (
                  SELECT id
                  FROM sb_recovery_escalation_dispatch_events
                  WHERE (status='PENDING' AND
                         COALESCE(next_attempt_at,CURRENT_TIMESTAMP)<=CURRENT_TIMESTAMP)
                     OR (status='RETRY' AND
                         COALESCE(next_attempt_at,CURRENT_TIMESTAMP)<=CURRENT_TIMESTAMP)
                     OR (status='CLAIMED' AND claimed_until < CURRENT_TIMESTAMP)
                  ORDER BY COALESCE(next_attempt_at,created_at),id
                  FOR UPDATE SKIP LOCKED
                  LIMIT ?
                )
                UPDATE sb_recovery_escalation_dispatch_events e
                SET status='CLAIMED',lease_token=?,claimed_until=
                    CURRENT_TIMESTAMP + (? * INTERVAL '1 second'),
                    attempt_count=attempt_count+1,updated_at=CURRENT_TIMESTAMP
                FROM picked
                WHERE e.id=picked.id
                RETURNING e.id,e.incident_id,e.instance_id,e.level_number,
                          e.target_role,e.target_username,e.lease_token,e.attempt_count
                """, (rs, row) -> new ClaimedDispatch(rs.getLong("id"),
                rs.getLong("incident_id"), rs.getLong("instance_id"),
                rs.getInt("level_number"), rs.getString("target_role"),
                rs.getString("target_username"), rs.getString("lease_token"),
                rs.getInt("attempt_count")), limit, token, leaseSeconds);
    }

    String recipient(String username, String fallbackEmail) {
        if (username != null && !username.isBlank()) {
            List<String> matches = jdbc.query("""
                    SELECT email FROM sb_user_notification_addresses
                    WHERE username=? AND enabled=TRUE
                    """, (rs, row) -> rs.getString(1), username);
            if (!matches.isEmpty()) return matches.get(0);
        }
        return fallbackEmail;
    }

    boolean markDelivered(ClaimedDispatch event) {
        return jdbc.update("""
                UPDATE sb_recovery_escalation_dispatch_events
                SET status='SENT',delivered_at=CURRENT_TIMESTAMP,
                    claimed_until=NULL,lease_token=NULL,last_error=NULL,
                    updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='CLAIMED' AND lease_token=?
                """, event.id(), event.leaseToken()) == 1;
    }

    boolean markRetry(ClaimedDispatch event, long delaySeconds, String error) {
        return jdbc.update("""
                UPDATE sb_recovery_escalation_dispatch_events
                SET status='RETRY',
                    next_attempt_at=CURRENT_TIMESTAMP + (? * INTERVAL '1 second'),
                    claimed_until=NULL,lease_token=NULL,last_error=?,
                    updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='CLAIMED' AND lease_token=?
                """, delaySeconds, safe(error), event.id(), event.leaseToken()) == 1;
    }

    boolean markFailed(ClaimedDispatch event, String error) {
        return jdbc.update("""
                UPDATE sb_recovery_escalation_dispatch_events
                SET status='FAILED',claimed_until=NULL,lease_token=NULL,
                    last_error=?,updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='CLAIMED' AND lease_token=?
                """, safe(error), event.id(), event.leaseToken()) == 1;
    }

    int requestRetry(long id) {
        return jdbc.update("""
                UPDATE sb_recovery_escalation_dispatch_events
                SET status='RETRY',next_attempt_at=CURRENT_TIMESTAMP,
                    claimed_until=NULL,lease_token=NULL,last_error=NULL,
                    updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='FAILED'
                """, id);
    }

    DispatchEventView event(long id) {
        List<DispatchEventView> rows = jdbc.query("""
                SELECT id,incident_id,instance_id,level_number,target_role,
                       target_username,status,attempt_count,created_at,
                       next_attempt_at,delivered_at,last_error
                FROM sb_recovery_escalation_dispatch_events WHERE id=?
                """, (rs, row) -> map(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<DispatchEventView> events(String status, int limit) {
        if (status == null) {
            return jdbc.query("""
                    SELECT id,incident_id,instance_id,level_number,target_role,
                           target_username,status,attempt_count,created_at,
                           next_attempt_at,delivered_at,last_error
                    FROM sb_recovery_escalation_dispatch_events
                    ORDER BY created_at DESC,id DESC LIMIT ?
                    """, (rs, row) -> map(rs), limit);
        }
        return jdbc.query("""
                SELECT id,incident_id,instance_id,level_number,target_role,
                       target_username,status,attempt_count,created_at,
                       next_attempt_at,delivered_at,last_error
                FROM sb_recovery_escalation_dispatch_events
                WHERE status=? ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> map(rs), status, limit);
    }

    private static DispatchEventView map(ResultSet rs) throws SQLException {
        return new DispatchEventView(rs.getLong("id"), rs.getLong("incident_id"),
                rs.getLong("instance_id"), rs.getInt("level_number"),
                rs.getString("target_role"), rs.getString("target_username"),
                rs.getString("status"), rs.getInt("attempt_count"),
                rs.getTimestamp("created_at").toInstant(),
                instant(rs.getTimestamp("next_attempt_at")),
                instant(rs.getTimestamp("delivered_at")), rs.getString("last_error"));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static String safe(String value) {
        if (value == null) return "Unspecified dispatch error";
        String cleaned = value.replaceAll("[\\r\\n\\t]", " ");
        cleaned = cleaned.replaceAll("(?i)(password|token|secret|api[_-]?key)=\\S+",
                "$1=[REDACTED]");
        return cleaned.substring(0, Math.min(500, cleaned.length()));
    }
}

@Service
class DispatchWorkerService {
    private static final Set<String> STATUSES =
            Set.of("PENDING", "CLAIMED", "RETRY", "SENT", "FAILED");
    private final DispatchWorkerRepository repository;
    private final JavaMailSender mailSender;
    private final DispatchWorkerProperties properties;

    DispatchWorkerService(DispatchWorkerRepository repository,
            JavaMailSender mailSender, DispatchWorkerProperties properties) {
        this.repository = repository;
        this.mailSender = mailSender;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${app.escalation-dispatch.fixed-delay-ms:15000}")
    public void scheduledRun() {
        if (properties.enabled()) runBatch();
    }

    DispatchRunResult runBatch() {
        validateConfiguration();
        List<ClaimedDispatch> claimed = repository.claimBatch(
                bounded(properties.batchSize(), 200),
                Math.max(30, Math.min(properties.leaseSeconds(), 3600)));
        int delivered = 0;
        int retry = 0;
        int failed = 0;
        for (ClaimedDispatch event : claimed) {
            try {
                String recipient = repository.recipient(
                        event.targetUsername(), properties.fallbackEmail());
                if (recipient == null || recipient.isBlank()) {
                    throw new IllegalStateException(
                            "No verified recipient or fallback email is configured.");
                }
                send(event, recipient);
                if (repository.markDelivered(event)) delivered++;
            } catch (Exception ex) {
                if (event.attemptCount() >= properties.maxAttempts()) {
                    if (repository.markFailed(event, ex.getMessage())) failed++;
                } else {
                    long delay = backoffSeconds(event.attemptCount());
                    if (repository.markRetry(event, delay, ex.getMessage())) retry++;
                }
            }
        }
        return new DispatchRunResult(claimed.size(), delivered, retry, failed, Instant.now());
    }

    DispatchEventView event(long id) {
        DispatchEventView event = repository.event(id);
        if (event == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Dispatch event not found.");
        return event;
    }

    List<DispatchEventView> events(String status, int limit) {
        String normalized = status == null || status.isBlank()
                ? null : status.trim().toUpperCase(Locale.ROOT);
        if (normalized != null && !STATUSES.contains(normalized)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported dispatch status.");
        }
        return repository.events(normalized, Math.max(1, Math.min(limit, 500)));
    }

    void retry(long id) {
        DispatchEventView event = event(id);
        if (!"FAILED".equals(event.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only FAILED events can be manually retried.");
        }
        if (repository.requestRetry(id) != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Event state changed; refresh and retry.");
        }
    }

    private void send(ClaimedDispatch event, String recipient) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(properties.fromAddress());
        message.setTo(recipient);
        message.setSubject("[Backup recovery escalation] Incident #"
                + event.incidentId() + " — level " + event.levelNumber());
        message.setText("""
                A backup recovery incident escalation has been queued.

                Incident ID: %d
                Escalation workflow ID: %d
                Escalation level: %d
                Target role: %s
                Assigned username: %s

                Please review the incident in the recovery management system.
                """.formatted(event.incidentId(), event.instanceId(),
                event.levelNumber(), event.targetRole(),
                event.targetUsername() == null ? "Unassigned" : event.targetUsername()));
        mailSender.send(message);
    }

    private long backoffSeconds(int attempt) {
        long initial = Math.max(1, properties.initialBackoffSeconds());
        long maximum = Math.max(initial, properties.maxBackoffSeconds());
        int exponent = Math.min(30, Math.max(0, attempt - 1));
        long factor = 1L << exponent;
        if (initial > maximum / factor) return maximum;
        return Math.min(maximum, initial * factor);
    }

    private void validateConfiguration() {
        if (properties.maxAttempts() < 1 || properties.maxAttempts() > 20) {
            throw new IllegalStateException("max-attempts must be between 1 and 20.");
        }
        if (properties.fromAddress() == null || properties.fromAddress().isBlank()) {
            throw new IllegalStateException("A sender email address must be configured.");
        }
    }

    private static int bounded(int value, int max) {
        return Math.max(1, Math.min(value, max));
    }
}

@RestController
@RequestMapping("/api/recovery-escalation-dispatch")
class DispatchWorkerController {
    private final DispatchWorkerService service;

    DispatchWorkerController(DispatchWorkerService service) {
        this.service = service;
    }

    @PostMapping("/run")
    DispatchRunResult run() {
        return service.runBatch();
    }

    @GetMapping("/events")
    List<DispatchEventView> events(@RequestParam(required = false) String status,
            @RequestParam(defaultValue = "100") int limit) {
        return service.events(status, limit);
    }

    @GetMapping("/events/{id}")
    DispatchEventView event(@PathVariable long id) {
        return service.event(id);
    }

    @PostMapping("/events/{id}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void retry(@PathVariable long id) {
        service.retry(id);
    }
}

/*
 * PostgreSQL migration — run after Program 240 creates the dispatch table:
 *
 * ALTER TABLE sb_recovery_escalation_dispatch_events
 *   ADD COLUMN IF NOT EXISTS attempt_count INTEGER NOT NULL DEFAULT 0,
 *   ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMPTZ,
 *   ADD COLUMN IF NOT EXISTS claimed_until TIMESTAMPTZ,
 *   ADD COLUMN IF NOT EXISTS lease_token VARCHAR(36),
 *   ADD COLUMN IF NOT EXISTS delivered_at TIMESTAMPTZ,
 *   ADD COLUMN IF NOT EXISTS last_error VARCHAR(500),
 *   ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;
 *
 * CREATE INDEX IF NOT EXISTS idx_escalation_dispatch_due
 *   ON sb_recovery_escalation_dispatch_events(status,next_attempt_at,created_at);
 *
 * CREATE TABLE IF NOT EXISTS sb_user_notification_addresses (
 *   username VARCHAR(80) PRIMARY KEY,
 *   email VARCHAR(254) NOT NULL,
 *   enabled BOOLEAN NOT NULL DEFAULT TRUE,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * Optional recipient mappings (use verified, approved addresses):
 * INSERT INTO sb_user_notification_addresses(username,email)
 * VALUES ('operator1','operator1@example.com')
 * ON CONFLICT(username) DO UPDATE SET
 *   email=EXCLUDED.email,enabled=TRUE,updated_at=CURRENT_TIMESTAMP;
 *
 * Operational notes:
 * - Ensure Program 240's status CHECK constraint includes CLAIMED, RETRY,
 *   SENT and FAILED. Its original table definition already includes these.
 * - Existing PENDING events become eligible immediately after migration.
 * - Set a fallback email if target usernames are not mapped.
 * - Use a lease longer than the SMTP timeout. If delivery takes longer than
 *   the lease, another worker may reclaim the event; tune both values together.
 * - The worker claims rows atomically across instances with SKIP LOCKED.
 * - A process crash after SMTP accepts a message but before markDelivered can
 *   cause a duplicate on lease expiry. Exactly-once email cannot be guaranteed.
 * - Restrict manual run/retry endpoints with production operator roles,
 *   rate limits and audit logging. Store SMTP credentials in a secret manager.
 * - Add tests for concurrent claims, lease expiry, retry limits, invalid
 *   recipients, SMTP failures and ambiguous SMTP timeouts before production.
 */
