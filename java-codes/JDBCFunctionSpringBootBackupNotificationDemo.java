/*
 * Program 214: Spring Boot PostgreSQL Backup Email Notification Demo
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-mail
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * Integrates with Program 213's sb_backup_monitor_alerts table and
 * Program 212's sb_users table. This application adds a durable notification
 * outbox so transient SMTP failures can be retried without losing alerts.
 *
 * application.properties (use environment variables / a secret manager):
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *
 *   spring.mail.host=${SMTP_HOST}
 *   spring.mail.port=${SMTP_PORT:587}
 *   spring.mail.username=${SMTP_USERNAME}
 *   spring.mail.password=${SMTP_PASSWORD}
 *   spring.mail.properties.mail.smtp.auth=true
 *   spring.mail.properties.mail.smtp.starttls.enable=true
 *   spring.mail.properties.mail.smtp.connectiontimeout=5000
 *   spring.mail.properties.mail.smtp.timeout=5000
 *   spring.mail.properties.mail.smtp.writetimeout=5000
 *
 *   backup.notification.from=${BACKUP_NOTIFICATION_FROM}
 *   backup.notification.recipients=${BACKUP_NOTIFICATION_RECIPIENTS}
 *   backup.notification.scan-delay-ms=${BACKUP_NOTIFICATION_SCAN_DELAY_MS:30000}
 *   backup.notification.retry-delay-seconds=${BACKUP_NOTIFICATION_RETRY_DELAY_SECONDS:60}
 *   backup.notification.max-attempts=${BACKUP_NOTIFICATION_MAX_ATTEMPTS:5}
 *
 * Endpoints (HTTP Basic learning example; users are read from sb_users):
 *   GET  /api/backup-notifications
 *   POST /api/backup-notifications/test
 *   POST /api/backup-notifications/{id}/retry
 *
 * Set BACKUP_NOTIFICATION_RECIPIENTS to a comma-separated allowlisted list.
 * This demo intentionally does not accept arbitrary recipient addresses from
 * API callers, preventing the endpoint from becoming an email relay.
 *
 * Outbox states: PENDING, SENT, FAILED. A unique alert_id prevents duplicate
 * queue entries. Failed attempts are retried with a configurable delay and
 * capped attempt count. The outbox stores a snapshot of the alert subject/body
 * so later edits to the source alert do not rewrite notification history.
 *
 * Production notes:
 * - Use a dedicated SMTP provider, verified sender domain and SPF/DKIM/DMARC.
 * - Restrict notification recipients and protect SMTP credentials.
 * - Consider provider webhooks for final delivery/bounce status; SMTP acceptance
 *   is not proof that a recipient's mailbox received or displayed the message.
 * - Add rate limits, template localization, unsubscribe/operational policies,
 *   and monitoring for a growing pending queue.
 */

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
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
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@SpringBootApplication
@EnableScheduling
public class JDBCFunctionSpringBootBackupNotificationDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootBackupNotificationDemo.class, args);
    }
}

@Configuration
class BackupNotificationSecurityConfiguration {
    @Bean
    UserDetailsService backupNotificationUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) {
                throw new UsernameNotFoundException("User not found.");
            }
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("BACKUP_NOTIFICATION_USER").build();
        };
    }

    @Bean
    SecurityFilterChain backupNotificationSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/backup-notifications/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record BackupNotificationRecord(
        long id, Long alertId, String recipient, String subject, String status,
        int attempts, Instant createdAt, Instant sentAt, Instant nextAttemptAt,
        String lastError) {}

record BackupNotificationTestRequest(
        @NotBlank @Size(max = 120) String subject,
        @NotBlank @Size(max = 2000) String message) {}

@Repository
class BackupNotificationRepository {
    private final JdbcTemplate jdbc;

    BackupNotificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public int enqueueOpenAlerts(List<String> recipients) {
        int inserted = 0;
        for (String recipient : recipients) {
            inserted += jdbc.update("""
                    INSERT INTO sb_backup_notification_outbox
                      (alert_id,recipient,subject,body,status,next_attempt_at)
                    SELECT a.id,?,('[' || a.severity || '] PostgreSQL backup alert'),
                           a.message,'PENDING',CURRENT_TIMESTAMP
                    FROM sb_backup_monitor_alerts a
                    WHERE a.acknowledged_at IS NULL
                    ON CONFLICT (alert_id,recipient) DO NOTHING
                    """, recipient);
        }
        return inserted;
    }

    @Transactional
    public List<BackupNotificationRecord> claimDue(int batchSize) {
        // Row locks prevent multiple application instances from claiming the
        // same pending notification concurrently.
        List<BackupNotificationRecord> due = jdbc.query("""
                SELECT * FROM sb_backup_notification_outbox
                WHERE status IN ('PENDING','FAILED')
                  AND next_attempt_at <= CURRENT_TIMESTAMP
                  AND attempts < max_attempts
                ORDER BY created_at,id
                FOR UPDATE SKIP LOCKED
                LIMIT ?
                """, (rs, row) -> map(rs), batchSize);
        for (BackupNotificationRecord record : due) {
            jdbc.update("""
                    UPDATE sb_backup_notification_outbox
                    SET status='PENDING',attempts=attempts+1,
                        last_error=NULL
                    WHERE id=?
                    """, record.id());
        }
        // The transaction releases row locks on return. A production outbox
        // should add a lease/IN_PROGRESS state to protect long SMTP sends.
        return due;
    }

    public void markSent(long id) {
        jdbc.update("""
                UPDATE sb_backup_notification_outbox
                SET status='SENT',sent_at=CURRENT_TIMESTAMP,last_error=NULL
                WHERE id=?
                """, id);
    }

    public void markFailed(long id, String safeError, int retryDelaySeconds,
                           int maxAttempts, int attemptNumber) {
        boolean exhausted = attemptNumber >= maxAttempts;
        jdbc.update("""
                UPDATE sb_backup_notification_outbox
                SET status='FAILED',last_error=?,
                    next_attempt_at=CASE WHEN ? THEN next_attempt_at
                      ELSE CURRENT_TIMESTAMP + (? * INTERVAL '1 second') END
                WHERE id=?
                """, safeError, exhausted, retryDelaySeconds, id);
    }

    public List<BackupNotificationRecord> history(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_backup_notification_outbox
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> map(rs), limit);
    }

    public boolean retry(long id) {
        return jdbc.update("""
                UPDATE sb_backup_notification_outbox
                SET status='PENDING',attempts=0,next_attempt_at=CURRENT_TIMESTAMP,
                    last_error=NULL
                WHERE id=? AND status='FAILED'
                """, id) == 1;
    }

    public void enqueueTest(String recipient, String subject, String body) {
        jdbc.update("""
                INSERT INTO sb_backup_notification_outbox
                  (alert_id,recipient,subject,body,status,next_attempt_at)
                VALUES (NULL,?,?,?,'PENDING',CURRENT_TIMESTAMP)
                """, recipient, subject, body);
    }

    private BackupNotificationRecord map(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp sent = rs.getTimestamp("sent_at");
        Timestamp next = rs.getTimestamp("next_attempt_at");
        long alertIdValue = rs.getLong("alert_id");
        Long alertId = rs.wasNull() ? null : alertIdValue;
        return new BackupNotificationRecord(
                rs.getLong("id"), alertId, rs.getString("recipient"),
                rs.getString("subject"), rs.getString("status"),
                rs.getInt("attempts"),
                created == null ? null : created.toInstant(),
                sent == null ? null : sent.toInstant(),
                next == null ? null : next.toInstant(),
                rs.getString("last_error"));
    }
}

@Service
@Validated
class BackupNotificationService {
    private final BackupNotificationRepository repository;
    private final JavaMailSender mailSender;
    private final String sender;
    private final List<String> recipients;
    private final int retryDelaySeconds;
    private final int maxAttempts;

    BackupNotificationService(
            BackupNotificationRepository repository,
            JavaMailSender mailSender,
            @Value("${backup.notification.from}") String sender,
            @Value("${backup.notification.recipients}") String recipientSetting,
            @Value("${backup.notification.retry-delay-seconds:60}") int retryDelaySeconds,
            @Value("${backup.notification.max-attempts:5}") int maxAttempts) {
        this.repository = repository;
        this.mailSender = mailSender;
        this.sender = sender;
        this.recipients = Arrays.stream(recipientSetting.split(","))
                .map(String::trim).filter(value -> !value.isBlank())
                .distinct().toList();
        if (this.recipients.isEmpty()) {
            throw new IllegalStateException(
                    "Configure at least one backup notification recipient.");
        }
        this.retryDelaySeconds = Math.max(10, retryDelaySeconds);
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    @Scheduled(fixedDelayString = "${backup.notification.scan-delay-ms:30000}")
    public void scanAndDispatch() {
        repository.enqueueOpenAlerts(recipients);
        List<BackupNotificationRecord> batch = repository.claimDue(20);
        for (BackupNotificationRecord record : batch) {
            sendOne(record);
        }
    }

    public List<BackupNotificationRecord> history(int limit) {
        return repository.history(Math.max(1, Math.min(limit, 200)));
    }

    public void enqueueTest(BackupNotificationTestRequest request) {
        for (String recipient : recipients) {
            repository.enqueueTest(recipient, request.subject(), request.message());
        }
    }

    public void retry(long id) {
        if (id <= 0 || !repository.retry(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Failed notification not found.");
        }
    }

    private void sendOne(BackupNotificationRecord record) {
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(sender);
            message.setTo(record.recipient());
            message.setSubject(record.subject());
            message.setText(record.alertId() == null
                    ? "Backup notification test\n\n" + record.subject()
                        + "\n\n" + record.lastError()
                    : "A PostgreSQL backup monitoring alert requires attention.\n"
                        + "Alert ID: " + record.alertId()
                        + "\nDetails: " + record.subject());
            mailSender.send(message);
            repository.markSent(record.id());
        } catch (MailException exception) {
            int nextAttempt = record.attempts() + 1;
            repository.markFailed(record.id(),
                    "SMTP delivery attempt failed: " + exception.getClass().getSimpleName(),
                    retryDelaySeconds, maxAttempts, nextAttempt);
        }
    }
}

@RestController
@RequestMapping("/api/backup-notifications")
class BackupNotificationController {
    private final BackupNotificationService service;

    BackupNotificationController(BackupNotificationService service) {
        this.service = service;
    }

    @GetMapping
    public List<BackupNotificationRecord> history(
            @RequestParam(defaultValue = "50") int limit) {
        return service.history(limit);
    }

    @PostMapping("/test")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, String> test(
            @jakarta.validation.Valid @RequestBody BackupNotificationTestRequest request) {
        service.enqueueTest(request);
        return Map.of("message",
                "Test notification queued for configured recipients.");
    }

    @PostMapping("/{id}/retry")
    public Map<String, String> retry(@PathVariable long id) {
        service.retry(id);
        return Map.of("message", "Notification queued for retry.");
    }
}

/*
 * Add to src/main/resources/schema.sql after Program 213's schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_backup_notification_outbox (
 *   id BIGSERIAL PRIMARY KEY,
 *   alert_id BIGINT REFERENCES sb_backup_monitor_alerts(id) ON DELETE SET NULL,
 *   recipient VARCHAR(320) NOT NULL,
 *   subject VARCHAR(200) NOT NULL,
 *   body TEXT NOT NULL,
 *   status VARCHAR(12) NOT NULL
 *     CHECK (status IN ('PENDING','SENT','FAILED')),
 *   attempts INTEGER NOT NULL DEFAULT 0,
 *   max_attempts INTEGER NOT NULL DEFAULT 5,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   sent_at TIMESTAMPTZ,
 *   next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   last_error VARCHAR(300)
 * );
 *
 * CREATE UNIQUE INDEX IF NOT EXISTS uq_sb_notification_alert_recipient
 *   ON sb_backup_notification_outbox(alert_id,recipient)
 *   WHERE alert_id IS NOT NULL;
 *
 * CREATE INDEX IF NOT EXISTS idx_sb_notification_due
 *   ON sb_backup_notification_outbox(status,next_attempt_at,created_at);
 *
 * Test:
 * 1. Apply Program 213's schema and this outbox schema.
 * 2. Configure SMTP credentials and an allowlisted recipient.
 * 3. Authenticate with a user from Program 212's sb_users table.
 * 4. POST /api/backup-notifications/test with a subject and message.
 * 5. GET /api/backup-notifications to inspect queued/sent/failed status.
 * 6. Create an open alert in sb_backup_monitor_alerts; the scheduled scan
 *    queues a message for each configured recipient.
 * 7. Simulate SMTP misconfiguration in a test environment and inspect retries.
 *
 * Important implementation exercise:
 * claimDue increments attempt count in a short transaction before sending.
 * For high-volume production workloads, implement an IN_PROGRESS lease with
 * lease expiry and reclaim logic, exponential backoff with jitter, bounded
 * concurrency, and provider delivery webhooks. Do not treat SMTP acceptance
 * as final mailbox delivery.
 */
