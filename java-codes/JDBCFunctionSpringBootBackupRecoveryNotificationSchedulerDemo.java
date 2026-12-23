/*
 * Program 235: Spring Boot PostgreSQL Backup Recovery Notification Scheduler
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-mail
 *   spring-boot-starter-validation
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
 *   app.notification-scheduler.enabled=true
 *   app.notification-scheduler.fixed-delay-ms=60000
 *   app.notification-scheduler.batch-size=25
 *
 * Scheduled worker:
 *   - periodically claims due notification delivery rows;
 *   - sends mail and records SENT/FAILED state;
 *   - uses PostgreSQL FOR UPDATE SKIP LOCKED to avoid two workers claiming
 *     the same row at the same time;
 *   - records each scheduler run, counts and error summaries;
 *   - retries only failed rows whose next_attempt_at is due and whose
 *     attempts remain below max_attempts.
 *
 * APIs (HTTP Basic authentication):
 *   GET  /api/recovery-notification-scheduler/runs?limit=50
 *   GET  /api/recovery-notification-scheduler/runs/{runId}
 *   POST /api/recovery-notification-scheduler/run-now
 *
 * Existing tables:
 *   sb_users(username,password_hash)
 *   sb_recovery_notification_deliveries (Program 233)
 *   sb_recovery_compliance_alerts (Program 232)
 *
 * Apply the scheduler-run schema at the bottom before starting.
 *
 * This scheduler uses a PostgreSQL transaction to claim a row, then sends
 * email outside that claim transaction. A crash after SMTP accepts a message
 * but before the SENT update can still cause a duplicate on retry. Exactly-once
 * email delivery cannot be guaranteed by a database lock alone.
 */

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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(NotificationSchedulerProperties.class)
public class JDBCFunctionSpringBootBackupRecoveryNotificationSchedulerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryNotificationSchedulerDemo.class,
                args);
    }
}

@ConfigurationProperties(prefix = "app.notification-scheduler")
record NotificationSchedulerProperties(boolean enabled, long fixedDelayMs,
                                       int batchSize) {}

@Configuration
class RecoveryNotificationSchedulerConfiguration {
    @Bean
    UserDetailsService recoveryNotificationSchedulerUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_NOTIFICATION_SCHEDULER").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryNotificationSchedulerSecurity(HttpSecurity http)
            throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-notification-scheduler/**")
                        .authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record ClaimedNotification(long id, long alertId, String recipient,
                           String severity, String description,
                           Instant alertCreatedAt, int attempts, int maxAttempts) {}

record SchedulerRun(long id, String triggerType, String status,
                    int selectedCount, int sentCount, int failedCount,
                    int skippedCount, String errorSummary,
                    Instant startedAt, Instant completedAt) {}

record SchedulerRunResult(long runId, String status, int selected,
                          int sent, int failed, int skipped) {}

@Repository
class RecoveryNotificationSchedulerRepository {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    RecoveryNotificationSchedulerRepository(JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    long startRun(String triggerType) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_notification_scheduler_runs
                  (trigger_type,status,started_at)
                VALUES (?,'RUNNING',CURRENT_TIMESTAMP) RETURNING id
                """, Long.class, triggerType);
        if (id == null) throw new IllegalStateException("Could not create scheduler run.");
        return id;
    }

    List<ClaimedNotification> claimDue(int batchSize) {
        return transactions.execute(status -> jdbc.query("""
                WITH due AS (
                  SELECT d.id
                  FROM sb_recovery_notification_deliveries d
                  WHERE (d.status='PENDING'
                         AND (d.next_attempt_at IS NULL
                              OR d.next_attempt_at <= CURRENT_TIMESTAMP))
                     OR (d.status='FAILED'
                         AND d.attempts < d.max_attempts
                         AND d.next_attempt_at IS NOT NULL
                         AND d.next_attempt_at <= CURRENT_TIMESTAMP)
                  ORDER BY COALESCE(d.next_attempt_at,d.created_at),d.id
                  FOR UPDATE SKIP LOCKED
                  LIMIT ?
                )
                UPDATE sb_recovery_notification_deliveries d
                SET status='PROCESSING',attempts=d.attempts+1,
                    updated_at=CURRENT_TIMESTAMP,last_error=NULL
                FROM due
                JOIN sb_recovery_compliance_alerts a ON TRUE
                WHERE d.id=due.id AND a.id=d.alert_id
                RETURNING d.id,d.alert_id,d.recipient,d.attempts,d.max_attempts,
                          a.severity,a.description,a.created_at
                """, (rs, row) -> mapClaimed(rs), batchSize));
    }

    void markSent(long id) {
        jdbc.update("""
                UPDATE sb_recovery_notification_deliveries
                SET status='SENT',sent_at=CURRENT_TIMESTAMP,
                    updated_at=CURRENT_TIMESTAMP,last_error=NULL,next_attempt_at=NULL
                WHERE id=? AND status='PROCESSING'
                """, id);
    }

    void markFailed(long id, String error) {
        jdbc.update("""
                UPDATE sb_recovery_notification_deliveries
                SET status='FAILED',last_error=?,updated_at=CURRENT_TIMESTAMP,
                    next_attempt_at=CASE WHEN attempts < max_attempts
                      THEN CURRENT_TIMESTAMP
                           + (LEAST(3600,POWER(2,attempts)::int) * INTERVAL '1 second')
                      ELSE NULL END
                WHERE id=? AND status='PROCESSING'
                """, safeError(error), id);
    }

    void finishRun(long id, String status, int selected, int sent,
                   int failed, int skipped, String error) {
        jdbc.update("""
                UPDATE sb_recovery_notification_scheduler_runs
                SET status=?,selected_count=?,sent_count=?,failed_count=?,
                    skipped_count=?,error_summary=?,completed_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='RUNNING'
                """, status, selected, sent, failed, skipped,
                safeError(error), id);
    }

    List<SchedulerRun> runs(int limit) {
        return jdbc.query("""
                SELECT id,trigger_type,status,selected_count,sent_count,failed_count,
                       skipped_count,error_summary,started_at,completed_at
                FROM sb_recovery_notification_scheduler_runs
                ORDER BY started_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapRun(rs), limit);
    }

    SchedulerRun run(long id) {
        List<SchedulerRun> rows = jdbc.query("""
                SELECT id,trigger_type,status,selected_count,sent_count,failed_count,
                       skipped_count,error_summary,started_at,completed_at
                FROM sb_recovery_notification_scheduler_runs WHERE id=?
                """, (rs, row) -> mapRun(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static ClaimedNotification mapClaimed(ResultSet rs) throws SQLException {
        return new ClaimedNotification(rs.getLong("id"), rs.getLong("alert_id"),
                rs.getString("recipient"), rs.getString("severity"),
                rs.getString("description"), rs.getTimestamp("created_at").toInstant(),
                rs.getInt("attempts"), rs.getInt("max_attempts"));
    }

    private static SchedulerRun mapRun(ResultSet rs) throws SQLException {
        Timestamp completed = rs.getTimestamp("completed_at");
        return new SchedulerRun(rs.getLong("id"), rs.getString("trigger_type"),
                rs.getString("status"), rs.getInt("selected_count"),
                rs.getInt("sent_count"), rs.getInt("failed_count"),
                rs.getInt("skipped_count"), rs.getString("error_summary"),
                rs.getTimestamp("started_at").toInstant(),
                completed == null ? null : completed.toInstant());
    }

    private static String safeError(String value) {
        if (value == null) return null;
        String cleaned = value.replaceAll("[\\r\\n\\t]", " ")
                .replaceAll("(?i)(password|token|secret)=\\S+", "$1=[REDACTED]");
        return cleaned.substring(0, Math.min(500, cleaned.length()));
    }
}

@Service
class RecoveryNotificationSchedulerService {
    private final RecoveryNotificationSchedulerRepository repository;
    private final JavaMailSender mailSender;
    private final NotificationSchedulerProperties properties;
    private final String fromAddress;
    private final AtomicBoolean localRunGuard = new AtomicBoolean(false);

    RecoveryNotificationSchedulerService(
            RecoveryNotificationSchedulerRepository repository,
            JavaMailSender mailSender,
            NotificationSchedulerProperties properties,
            org.springframework.core.env.Environment environment) {
        this.repository = repository;
        this.mailSender = mailSender;
        this.properties = properties;
        this.fromAddress = environment.getProperty("app.notifications.from", "");
    }

    @Scheduled(fixedDelayString = "${app.notification-scheduler.fixed-delay-ms:60000}")
    public void scheduledRun() {
        if (!properties.enabled()) return;
        execute("SCHEDULED");
    }

    SchedulerRunResult runNow() {
        return execute("MANUAL");
    }

    private SchedulerRunResult execute(String triggerType) {
        if (!localRunGuard.compareAndSet(false, true)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A scheduler run is already active in this application instance.");
        }
        long runId = 0;
        int sent = 0, failed = 0, skipped = 0;
        List<ClaimedNotification> claimed = new ArrayList<>();
        try {
            runId = repository.startRun(triggerType);
            claimed = repository.claimDue(Math.max(1, Math.min(properties.batchSize(), 100)));
            for (ClaimedNotification item : claimed) {
                try {
                    if (fromAddress.isBlank()) {
                        throw new IllegalStateException(
                                "app.notifications.from is not configured.");
                    }
                    SimpleMailMessage message = new SimpleMailMessage();
                    message.setFrom(fromAddress);
                    message.setTo(item.recipient());
                    message.setSubject("[Backup Compliance] " + item.severity()
                            + " alert #" + item.alertId());
                    message.setText("A backup recovery compliance alert requires attention.\n\n"
                            + "Alert ID: " + item.alertId() + "\n"
                            + "Severity: " + item.severity() + "\n"
                            + "Description: " + item.description() + "\n"
                            + "Created: " + item.alertCreatedAt() + "\n");
                    mailSender.send(message);
                    repository.markSent(item.id());
                    sent++;
                } catch (Exception e) {
                    repository.markFailed(item.id(), e.getMessage());
                    failed++;
                }
            }
            String status = failed == 0 ? "COMPLETED"
                    : sent > 0 ? "COMPLETED_WITH_ERRORS" : "FAILED";
            repository.finishRun(runId, status, claimed.size(), sent, failed,
                    skipped, null);
            return new SchedulerRunResult(runId, status, claimed.size(),
                    sent, failed, skipped);
        } catch (Exception e) {
            if (runId > 0) {
                repository.finishRun(runId, "FAILED", claimed.size(), sent,
                        failed, skipped, e.getMessage());
            }
            throw e;
        } finally {
            localRunGuard.set(false);
        }
    }

    List<SchedulerRun> runs(int limit) {
        return repository.runs(Math.max(1, Math.min(limit, 200)));
    }

    SchedulerRun run(long id) {
        SchedulerRun run = repository.run(id);
        if (run == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Scheduler run not found.");
        return run;
    }
}

@RestController
@RequestMapping("/api/recovery-notification-scheduler")
class RecoveryNotificationSchedulerController {
    private final RecoveryNotificationSchedulerService service;

    RecoveryNotificationSchedulerController(RecoveryNotificationSchedulerService service) {
        this.service = service;
    }

    @PostMapping("/run-now")
    SchedulerRunResult runNow() {
        return service.runNow();
    }

    @GetMapping("/runs")
    List<SchedulerRun> runs(@RequestParam(defaultValue = "50") int limit) {
        return service.runs(limit);
    }

    @GetMapping("/runs/{runId}")
    SchedulerRun run(@PathVariable long runId) {
        return service.run(runId);
    }
}

/*
 * PostgreSQL schema:
 *
 * ALTER TABLE sb_recovery_notification_deliveries
 *   DROP CONSTRAINT IF EXISTS sb_recovery_notification_deliveries_status_check;
 * ALTER TABLE sb_recovery_notification_deliveries
 *   ADD CONSTRAINT sb_recovery_notification_deliveries_status_check
 *   CHECK (status IN ('PENDING','PROCESSING','SENT','FAILED'));
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_notification_due
 *   ON sb_recovery_notification_deliveries(status,next_attempt_at,created_at);
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_notification_scheduler_runs (
 *   id BIGSERIAL PRIMARY KEY,
 *   trigger_type VARCHAR(20) NOT NULL CHECK (trigger_type IN ('SCHEDULED','MANUAL')),
 *   status VARCHAR(30) NOT NULL
 *     CHECK (status IN ('RUNNING','COMPLETED','COMPLETED_WITH_ERRORS','FAILED')),
 *   selected_count INTEGER NOT NULL DEFAULT 0,
 *   sent_count INTEGER NOT NULL DEFAULT 0,
 *   failed_count INTEGER NOT NULL DEFAULT 0,
 *   skipped_count INTEGER NOT NULL DEFAULT 0,
 *   error_summary VARCHAR(500),
 *   started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   completed_at TIMESTAMPTZ
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_notification_scheduler_runs_started
 *   ON sb_recovery_notification_scheduler_runs(started_at DESC);
 *
 * Operational notes:
 * - Apply the status CHECK migration carefully against existing rows before
 *   enabling the worker. Review existing values first.
 * - A PROCESSING row can be stranded if the process crashes. Production needs
 *   a lease/claimed_at field and a recovery job to reclaim stale claims.
 * - PostgreSQL SKIP LOCKED prevents concurrent workers claiming the same row
 *   during the claim transaction. The PROCESSING state persists after commit.
 * - The AtomicBoolean only prevents overlapping runs in one JVM; multiple
 *   application instances can run concurrently, though row claiming is safe.
 * - The mail-send/database-update gap can cause duplicates. Use provider
 *   idempotency where supported and monitor stale PROCESSING rows.
 * - This sample sends all due rows in the shared delivery queue. In production,
 *   apply recipient/tenant authorization and preference checks before sending.
 * - Add tests for retry timing, concurrent claims, stale claims and SMTP errors.
 */
