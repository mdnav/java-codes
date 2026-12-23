/*
 * Program 233: Spring Boot PostgreSQL Backup Recovery Compliance Notification Service
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   spring-boot-starter-mail
 *   PostgreSQL JDBC driver (runtime)
 *
 * Configuration:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.mail.host=${SMTP_HOST}
 *   spring.mail.port=${SMTP_PORT:587}
 *   spring.mail.username=${SMTP_USERNAME}
 *   spring.mail.password=${SMTP_PASSWORD}
 *   spring.mail.properties.mail.smtp.auth=true
 *   spring.mail.properties.mail.smtp.starttls.enable=true
 *   app.notifications.from=${MAIL_FROM}
 *
 * Workflow:
 *   1. Poll unsent compliance alerts from Program 232.
 *   2. Resolve opted-in recipients from notification preferences.
 *   3. Create one delivery record per recipient and alert.
 *   4. Send email and record SENT or FAILED status.
 *   5. Retry failed or pending deliveries with bounded attempts.
 *
 * APIs (HTTP Basic authentication):
 *   POST /api/recovery-compliance-notifications/process?batchSize=20
 *   GET  /api/recovery-compliance-notifications/preferences
 *   PUT  /api/recovery-compliance-notifications/preferences
 *   GET  /api/recovery-compliance-notifications/deliveries?status=FAILED
 *   POST /api/recovery-compliance-notifications/deliveries/{id}/retry
 *
 * Existing tables expected:
 *   sb_users(username,password_hash)
 *   sb_recovery_compliance_alerts (Program 232)
 *
 * Schema for preferences and delivery queue is at the bottom.
 * Email delivery requires valid SMTP settings. Without them, processing
 * records delivery failures rather than pretending notifications were sent.
 */

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@SpringBootApplication
@EnableConfigurationProperties(NotificationMailProperties.class)
public class JDBCFunctionSpringBootBackupRecoveryComplianceNotificationServiceDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryComplianceNotificationServiceDemo.class,
                args);
    }
}

@ConfigurationProperties(prefix = "app.notifications")
record NotificationMailProperties(String from) {}

@Configuration
class RecoveryNotificationSecurityConfiguration {
    @Bean
    UserDetailsService recoveryNotificationUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_NOTIFICATION_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryNotificationSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-compliance-notifications/**")
                        .authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record NotificationPreference(String emailAddress, boolean enabled,
                              boolean criticalOnly, int maxAttempts) {}

@Validated
record UpdateNotificationPreferenceRequest(
        @NotBlank @Email @Size(max = 254) String emailAddress,
        boolean enabled, boolean criticalOnly,
        int maxAttempts) {}

record NotificationDelivery(long id, long alertId, String recipient,
                            String status, int attempts, int maxAttempts,
                            String lastError, Instant createdAt,
                            Instant updatedAt, Instant nextAttemptAt) {}

record NotificationProcessResult(int selected, int sent, int failed,
                                 int skipped, List<Long> deliveryIds) {}

@Repository
class RecoveryNotificationRepository {
    private final JdbcTemplate jdbc;

    RecoveryNotificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    NotificationPreference preference(String username) {
        List<NotificationPreference> rows = jdbc.query("""
                SELECT email_address,enabled,critical_only,max_attempts
                FROM sb_recovery_notification_preferences WHERE username=?
                """, (rs, row) -> new NotificationPreference(
                rs.getString("email_address"), rs.getBoolean("enabled"),
                rs.getBoolean("critical_only"), rs.getInt("max_attempts")), username);
        return rows.isEmpty() ? null : rows.get(0);
    }

    void savePreference(String username, UpdateNotificationPreferenceRequest request) {
        jdbc.update("""
                INSERT INTO sb_recovery_notification_preferences
                  (username,email_address,enabled,critical_only,max_attempts,updated_at)
                VALUES (?,?,?,?,?,CURRENT_TIMESTAMP)
                ON CONFLICT (username) DO UPDATE SET
                  email_address=EXCLUDED.email_address,
                  enabled=EXCLUDED.enabled,
                  critical_only=EXCLUDED.critical_only,
                  max_attempts=EXCLUDED.max_attempts,
                  updated_at=CURRENT_TIMESTAMP
                """, username, request.emailAddress(), request.enabled(),
                request.criticalOnly(), request.maxAttempts());
    }

    List<AlertCandidate> candidates(int limit) {
        return jdbc.query("""
                SELECT a.id,a.severity,a.description,a.created_at
                FROM sb_recovery_compliance_alerts a
                WHERE a.status IN ('OPEN','ACKNOWLEDGED')
                  AND NOT EXISTS (
                    SELECT 1 FROM sb_recovery_notification_deliveries d
                    WHERE d.alert_id=a.id AND d.status IN ('PENDING','SENT')
                  )
                ORDER BY a.created_at,a.id
                LIMIT ?
                """, (rs, row) -> new AlertCandidate(rs.getLong("id"),
                rs.getString("severity"), rs.getString("description"),
                rs.getTimestamp("created_at").toInstant()), limit);
    }

    @Transactional
    Long createDelivery(long alertId, String recipient, int maxAttempts) {
        return jdbc.queryForObject("""
                INSERT INTO sb_recovery_notification_deliveries
                  (alert_id,recipient,status,attempts,max_attempts)
                VALUES (?,?, 'PENDING',0,?) RETURNING id
                """, Long.class, alertId, recipient, maxAttempts);
    }

    NotificationDelivery delivery(long id) {
        List<NotificationDelivery> rows = jdbc.query("""
                SELECT * FROM sb_recovery_notification_deliveries WHERE id=?
                """, (rs, row) -> mapDelivery(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<NotificationDelivery> deliveries(String status, int limit) {
        if (status == null || status.isBlank()) {
            return jdbc.query("""
                    SELECT * FROM sb_recovery_notification_deliveries
                    ORDER BY created_at DESC,id DESC LIMIT ?
                    """, (rs, row) -> mapDelivery(rs), limit);
        }
        return jdbc.query("""
                SELECT * FROM sb_recovery_notification_deliveries
                WHERE status=? ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapDelivery(rs), status, limit);
    }

    @Transactional
    boolean beginAttempt(long id) {
        return jdbc.update("""
                UPDATE sb_recovery_notification_deliveries
                SET status='PENDING',attempts=attempts+1,
                    updated_at=CURRENT_TIMESTAMP,last_error=NULL
                WHERE id=? AND status IN ('PENDING','FAILED')
                  AND attempts < max_attempts
                  AND (next_attempt_at IS NULL OR next_attempt_at <= CURRENT_TIMESTAMP)
                """, id) == 1;
    }

    void markSent(long id) {
        jdbc.update("""
                UPDATE sb_recovery_notification_deliveries
                SET status='SENT',sent_at=CURRENT_TIMESTAMP,
                    updated_at=CURRENT_TIMESTAMP,last_error=NULL,next_attempt_at=NULL
                WHERE id=?
                """, id);
    }

    void markFailed(long id, String error, boolean retryable) {
        jdbc.update("""
                UPDATE sb_recovery_notification_deliveries
                SET status='FAILED',last_error=?,updated_at=CURRENT_TIMESTAMP,
                    next_attempt_at=CASE WHEN ? AND attempts < max_attempts
                      THEN CURRENT_TIMESTAMP + (LEAST(3600,POWER(2,attempts)::int) * INTERVAL '1 second')
                      ELSE NULL END
                WHERE id=?
                """, safeError(error), retryable, id);
    }

    List<AlertCandidate> retryCandidates(int limit) {
        return jdbc.query("""
                SELECT a.id,a.severity,a.description,a.created_at
                FROM sb_recovery_notification_deliveries d
                JOIN sb_recovery_compliance_alerts a ON a.id=d.alert_id
                WHERE d.status='FAILED' AND d.attempts < d.max_attempts
                  AND d.next_attempt_at IS NOT NULL
                  AND d.next_attempt_at <= CURRENT_TIMESTAMP
                ORDER BY d.next_attempt_at,d.id
                LIMIT ?
                """, (rs, row) -> new AlertCandidate(rs.getLong("id"),
                rs.getString("severity"), rs.getString("description"),
                rs.getTimestamp("created_at").toInstant()), limit);
    }

    private NotificationDelivery mapDelivery(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new NotificationDelivery(rs.getLong("id"), rs.getLong("alert_id"),
                rs.getString("recipient"), rs.getString("status"),
                rs.getInt("attempts"), rs.getInt("max_attempts"),
                rs.getString("last_error"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                instant(rs.getTimestamp("next_attempt_at")));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static String safeError(String value) {
        if (value == null) return "Unspecified mail delivery error.";
        String cleaned = value.replaceAll("[\\r\\n\\t]", " ")
                .replaceAll("(?i)(password|token|secret)=\\S+", "$1=[REDACTED]");
        return cleaned.substring(0, Math.min(500, cleaned.length()));
    }
}

record AlertCandidate(long alertId, String severity,
                      String description, Instant createdAt) {}

@Service
class RecoveryNotificationService {
    private final RecoveryNotificationRepository repository;
    private final JavaMailSender mailSender;
    private final NotificationMailProperties properties;

    RecoveryNotificationService(RecoveryNotificationRepository repository,
            JavaMailSender mailSender, NotificationMailProperties properties) {
        this.repository = repository;
        this.mailSender = mailSender;
        this.properties = properties;
    }

    NotificationPreference preference(String username) {
        NotificationPreference preference = repository.preference(username);
        if (preference == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Notification preferences not configured.");
        return preference;
    }

    void updatePreference(String username, UpdateNotificationPreferenceRequest request) {
        if (request.maxAttempts() < 1 || request.maxAttempts() > 10) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "maxAttempts must be between 1 and 10.");
        }
        repository.savePreference(username, request);
    }

    NotificationProcessResult process(String actor, int batchSize) {
        NotificationPreference preference = repository.preference(actor);
        if (preference == null || !preference.enabled()) {
            return new NotificationProcessResult(0, 0, 0, 0, List.of());
        }
        List<AlertCandidate> candidates = repository.candidates(
                Math.max(1, Math.min(batchSize, 100)));
        int sent = 0, failed = 0, skipped = 0;
        java.util.ArrayList<Long> ids = new java.util.ArrayList<>();
        for (AlertCandidate candidate : candidates) {
            if (preference.criticalOnly() && !"CRITICAL".equals(candidate.severity())) {
                skipped++;
                continue;
            }
            Long id = repository.createDelivery(candidate.alertId(),
                    preference.emailAddress(), preference.maxAttempts());
            ids.add(id);
            if (deliver(id, candidate, preference.emailAddress())) sent++;
            else failed++;
        }
        return new NotificationProcessResult(candidates.size(), sent, failed, skipped, ids);
    }

    NotificationDelivery retry(long deliveryId, String actor) {
        NotificationDelivery delivery = repository.delivery(deliveryId);
        if (delivery == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Delivery not found.");
        NotificationPreference preference = repository.preference(actor);
        if (preference == null || !preference.enabled()
                || !preference.emailAddress().equalsIgnoreCase(delivery.recipient())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Only the configured recipient can retry this delivery.");
        }
        if (!repository.beginAttempt(deliveryId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Delivery is not eligible for retry or retry limit was reached.");
        }
        AlertCandidate candidate = new AlertCandidate(delivery.alertId(),
                "HIGH", "Backup recovery compliance alert", Instant.now());
        try {
            send(candidate, delivery.recipient());
            repository.markSent(deliveryId);
        } catch (Exception e) {
            repository.markFailed(deliveryId, e.getMessage(), true);
        }
        return repository.delivery(deliveryId);
    }

    List<NotificationDelivery> deliveries(String status, int limit) {
        if (status != null && !status.isBlank()
                && !List.of("PENDING", "SENT", "FAILED").contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "status must be PENDING, SENT, or FAILED.");
        }
        return repository.deliveries(status, Math.max(1, Math.min(limit, 200)));
    }

    private boolean deliver(long id, AlertCandidate candidate, String recipient) {
        if (!repository.beginAttempt(id)) return false;
        try {
            send(candidate, recipient);
            repository.markSent(id);
            return true;
        } catch (Exception e) {
            repository.markFailed(id, e.getMessage(), true);
            return false;
        }
    }

    private void send(AlertCandidate candidate, String recipient) {
        if (properties.from() == null || properties.from().isBlank()) {
            throw new IllegalStateException("app.notifications.from is not configured.");
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(properties.from());
        message.setTo(recipient);
        message.setSubject("[Backup Compliance] " + candidate.severity()
                + " alert #" + candidate.alertId());
        message.setText("A backup recovery compliance alert requires attention.\n\n"
                + "Alert ID: " + candidate.alertId() + "\n"
                + "Severity: " + candidate.severity() + "\n"
                + "Description: " + candidate.description() + "\n"
                + "Created: " + candidate.createdAt() + "\n");
        mailSender.send(message);
    }
}

@RestController
@RequestMapping("/api/recovery-compliance-notifications")
class RecoveryNotificationController {
    private final RecoveryNotificationService service;

    RecoveryNotificationController(RecoveryNotificationService service) {
        this.service = service;
    }

    @PostMapping("/process")
    NotificationProcessResult process(
            @RequestParam(defaultValue = "20") int batchSize,
            org.springframework.security.core.Authentication auth) {
        return service.process(auth.getName(), batchSize);
    }

    @GetMapping("/preferences")
    NotificationPreference preferences(
            org.springframework.security.core.Authentication auth) {
        return service.preference(auth.getName());
    }

    @PutMapping("/preferences")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void update(@jakarta.validation.Valid @RequestBody
            UpdateNotificationPreferenceRequest request,
            org.springframework.security.core.Authentication auth) {
        service.updatePreference(auth.getName(), request);
    }

    @GetMapping("/deliveries")
    List<NotificationDelivery> deliveries(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit) {
        return service.deliveries(status, limit);
    }

    @PostMapping("/deliveries/{id}/retry")
    NotificationDelivery retry(@PathVariable long id,
            org.springframework.security.core.Authentication auth) {
        return service.retry(id, auth.getName());
    }
}

/*
 * PostgreSQL schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_notification_preferences (
 *   username VARCHAR(80) PRIMARY KEY,
 *   email_address VARCHAR(254) NOT NULL,
 *   enabled BOOLEAN NOT NULL DEFAULT FALSE,
 *   critical_only BOOLEAN NOT NULL DEFAULT TRUE,
 *   max_attempts INTEGER NOT NULL DEFAULT 3
 *     CHECK (max_attempts BETWEEN 1 AND 10),
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_notification_deliveries (
 *   id BIGSERIAL PRIMARY KEY,
 *   alert_id BIGINT NOT NULL REFERENCES sb_recovery_compliance_alerts(id),
 *   recipient VARCHAR(254) NOT NULL,
 *   status VARCHAR(20) NOT NULL DEFAULT 'PENDING'
 *     CHECK (status IN ('PENDING','SENT','FAILED')),
 *   attempts INTEGER NOT NULL DEFAULT 0,
 *   max_attempts INTEGER NOT NULL CHECK (max_attempts BETWEEN 1 AND 10),
 *   last_error VARCHAR(500),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   sent_at TIMESTAMPTZ,
 *   next_attempt_at TIMESTAMPTZ,
 *   UNIQUE(alert_id,recipient)
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_notification_retry
 *   ON sb_recovery_notification_deliveries(status,next_attempt_at);
 *
 * Important production notes:
 * - This sample associates preferences with the authenticated username and
 *   processes alerts for that user's configured address. Add team/role-based
 *   recipient routing if multiple operators must receive each alert.
 * - The unique(alert_id,recipient) constraint intentionally prevents duplicate
 *   delivery rows; reprocessing an existing failed row should use its retry
 *   endpoint. A production worker should claim rows with FOR UPDATE SKIP LOCKED.
 * - SMTP sending is an external side effect. For robust delivery, use an
 *   outbox worker, idempotency key, provider message ID, and dead-letter queue.
 * - Retry delay uses exponential backoff capped at one hour.
 * - Do not expose raw SMTP errors to end users; stored errors are truncated
 *   and lightly redacted. Restrict delivery endpoints to authorized operators.
 * - Add rate limits, unsubscribe/consent handling, TLS verification, and tests.
 */
