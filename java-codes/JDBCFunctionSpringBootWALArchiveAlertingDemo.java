/*
 * Program 220: Spring Boot PostgreSQL WAL Archive Alerting Demo
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-mail
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * Properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   backup.wal.alert.failure-threshold=${WAL_FAILURE_THRESHOLD:1}
 *   backup.wal.alert.stale-minutes=${WAL_STALE_MINUTES:30}
 *   backup.wal.alert.recipient=${WAL_ALERT_RECIPIENT:}
 *   spring.mail.host=${SMTP_HOST:localhost}
 *   spring.mail.port=${SMTP_PORT:25}
 *   spring.mail.username=${SMTP_USER:}
 *   spring.mail.password=${SMTP_PASSWORD:}
 *   spring.mail.properties.mail.smtp.auth=${SMTP_AUTH:false}
 *   spring.mail.properties.mail.smtp.starttls.enable=${SMTP_STARTTLS:false}
 *
 * Alert sources:
 *   - PostgreSQL pg_stat_archiver.failed_count / last_failed_time
 *   - PostgreSQL pg_stat_archiver.last_archived_time for stale-archive checks
 *
 * Important: pg_stat_archiver counters are cumulative since the last reset.
 * This demo tracks the last observed counter in the database and alerts on
 * increases, rather than repeatedly alerting for an old failure count.
 * A stale archive check is meaningful only when the database is expected to
 * generate WAL; configure the threshold to match workload and archive policy.
 *
 * APIs (HTTP Basic authentication):
 *   POST /api/wal-alerts/check
 *   GET  /api/wal-alerts
 *   GET  /api/wal-alerts/{id}
 *
 * This program does not delete WAL files, change PostgreSQL settings or
 * attempt recovery. Email is optional; alerts are persisted even if SMTP fails.
 */

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@SpringBootApplication
public class JDBCFunctionSpringBootWALArchiveAlertingDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootWALArchiveAlertingDemo.class, args);
    }
}

@Configuration
class WalAlertSecurityConfiguration {
    @Bean
    UserDetailsService walAlertUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("WAL_ALERT_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain walAlertSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/wal-alerts/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record WalAlertStats(long archivedCount, long failedCount,
                     Instant lastArchivedAt, String lastArchivedWal,
                     Instant lastFailedAt, String lastFailedWal) {}

record WalAlertView(long id, String severity, String alertType,
                    String message, Instant createdAt,
                    String notificationStatus, String notificationError) {}

record WalAlertCheckResult(Instant checkedAt, long newFailureCount,
                           boolean staleArchive, int alertsCreated,
                           List<WalAlertView> alerts) {}

@Repository
class WalAlertRepository {
    private final JdbcTemplate jdbc;

    WalAlertRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    WalAlertStats readStats() {
        return jdbc.queryForObject("""
                SELECT archived_count,failed_count,last_archived_time,
                       last_archived_wal,last_failed_time,last_failed_wal
                FROM pg_stat_archiver
                """, (rs, row) -> new WalAlertStats(
                rs.getLong("archived_count"), rs.getLong("failed_count"),
                instant(rs.getTimestamp("last_archived_time")),
                rs.getString("last_archived_wal"),
                instant(rs.getTimestamp("last_failed_time")),
                rs.getString("last_failed_wal")));
    }

    long previousFailureCount() {
        Long value = jdbc.queryForObject("""
                SELECT last_failed_count FROM sb_wal_alert_state WHERE id=1
                """, Long.class);
        return value == null ? 0 : value;
    }

    @Transactional
    void updateState(long failedCount) {
        jdbc.update("""
                INSERT INTO sb_wal_alert_state(id,last_failed_count,updated_at)
                VALUES (1,?,CURRENT_TIMESTAMP)
                ON CONFLICT (id) DO UPDATE
                SET last_failed_count=EXCLUDED.last_failed_count,
                    updated_at=CURRENT_TIMESTAMP
                """, failedCount);
    }

    @Transactional
    WalAlertView createAlert(String severity, String type, String message) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_wal_alerts(severity,alert_type,message)
                VALUES (?,?,?) RETURNING id
                """, Long.class, severity, type, message);
        if (id == null) throw new IllegalStateException("Could not persist alert.");
        return get(id);
    }

    WalAlertView get(long id) {
        List<WalAlertView> rows = jdbc.query(
                "SELECT * FROM sb_wal_alerts WHERE id=?",
                (rs, row) -> map(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<WalAlertView> alerts(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_wal_alerts
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> map(rs), limit);
    }

    @Transactional
    void notificationResult(long id, boolean sent, String error) {
        jdbc.update("""
                UPDATE sb_wal_alerts
                SET notification_status=?,notification_error=?
                WHERE id=?
                """, sent ? "SENT" : "FAILED", error, id);
    }

    private WalAlertView map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new WalAlertView(rs.getLong("id"), rs.getString("severity"),
                rs.getString("alert_type"), rs.getString("message"),
                instant(rs.getTimestamp("created_at")),
                rs.getString("notification_status"),
                rs.getString("notification_error"));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}

@Service
class WalArchiveAlertService {
    private final WalAlertRepository repository;
    private final JavaMailSender mailSender;
    private final long failureThreshold;
    private final long staleMinutes;
    private final String recipient;

    WalArchiveAlertService(WalAlertRepository repository,
            JavaMailSender mailSender,
            @Value("${backup.wal.alert.failure-threshold:1}") long failureThreshold,
            @Value("${backup.wal.alert.stale-minutes:30}") long staleMinutes,
            @Value("${backup.wal.alert.recipient:}") String recipient) {
        this.repository = repository;
        this.mailSender = mailSender;
        this.failureThreshold = Math.max(1, failureThreshold);
        this.staleMinutes = Math.max(1, staleMinutes);
        this.recipient = recipient == null ? "" : recipient.trim();
    }

    WalAlertCheckResult check() {
        Instant now = Instant.now();
        WalAlertStats stats;
        try {
            stats = repository.readStats();
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Unable to read pg_stat_archiver. Check database privileges.");
        }

        long previous = repository.previousFailureCount();
        // A counter reset is treated as a new baseline, not a negative delta.
        long newFailures = stats.failedCount() >= previous
                ? stats.failedCount() - previous : 0;
        boolean stale = stats.lastArchivedAt() == null
                || Duration.between(stats.lastArchivedAt(), now).toMinutes() >= staleMinutes;

        java.util.ArrayList<WalAlertView> created = new java.util.ArrayList<>();
        if (newFailures >= failureThreshold) {
            created.add(persistAndNotify("CRITICAL", "ARCHIVE_FAILURE",
                    "PostgreSQL WAL archive failure counter increased by "
                            + newFailures + ". Last failed WAL: "
                            + safe(stats.lastFailedWal()) + "."));
        }
        if (stale) {
            created.add(persistAndNotify("WARNING", "ARCHIVE_STALE",
                    "No successful WAL archive has been recorded within "
                            + staleMinutes + " minutes. Last archived at: "
                            + stats.lastArchivedAt() + ". Confirm that WAL activity "
                            + "is expected and inspect archive_command."));
        }
        repository.updateState(stats.failedCount());
        return new WalAlertCheckResult(now, newFailures, stale, created.size(), created);
    }

    List<WalAlertView> alerts(int limit) {
        return repository.alerts(Math.max(1, Math.min(limit, 100)));
    }

    WalAlertView get(long id) {
        WalAlertView alert = repository.get(id);
        if (alert == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "WAL alert not found.");
        return alert;
    }

    private WalAlertView persistAndNotify(String severity, String type, String message) {
        WalAlertView alert = repository.createAlert(severity, type, message);
        if (recipient.isBlank()) {
            repository.notificationResult(alert.id(), false,
                    "No WAL_ALERT_RECIPIENT configured; alert persisted only.");
            return repository.get(alert.id());
        }
        try {
            SimpleMailMessage mail = new SimpleMailMessage();
            mail.setTo(recipient);
            mail.setSubject("[WAL " + severity + "] " + type);
            mail.setText(message + "\nAlert ID: " + alert.id());
            mailSender.send(mail);
            repository.notificationResult(alert.id(), true, null);
        } catch (Exception e) {
            repository.notificationResult(alert.id(), false,
                    safe(e.getMessage()));
        }
        return repository.get(alert.id());
    }

    private String safe(String value) {
        if (value == null || value.isBlank()) return "unknown";
        String cleaned = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return cleaned.substring(0, Math.min(250, cleaned.length()));
    }
}

@RestController
@RequestMapping("/api/wal-alerts")
class WalArchiveAlertController {
    private final WalArchiveAlertService service;

    WalArchiveAlertController(WalArchiveAlertService service) {
        this.service = service;
    }

    @PostMapping("/check")
    WalAlertCheckResult check() {
        return service.check();
    }

    @GetMapping
    List<WalAlertView> alerts(@RequestParam(defaultValue = "50") int limit) {
        return service.alerts(limit);
    }

    @GetMapping("/{id}")
    WalAlertView get(@PathVariable long id) {
        return service.get(id);
    }
}

/*
 * Schema additions:
 *
 * CREATE TABLE IF NOT EXISTS sb_wal_alert_state (
 *   id INTEGER PRIMARY KEY CHECK (id=1),
 *   last_failed_count BIGINT NOT NULL DEFAULT 0,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * INSERT INTO sb_wal_alert_state(id,last_failed_count)
 * VALUES (1,0) ON CONFLICT (id) DO NOTHING;
 *
 * CREATE TABLE IF NOT EXISTS sb_wal_alerts (
 *   id BIGSERIAL PRIMARY KEY,
 *   severity VARCHAR(12) NOT NULL CHECK (severity IN ('WARNING','CRITICAL')),
 *   alert_type VARCHAR(40) NOT NULL,
 *   message VARCHAR(1500) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   notification_status VARCHAR(12) NOT NULL DEFAULT 'PENDING'
 *     CHECK (notification_status IN ('PENDING','SENT','FAILED')),
 *   notification_error VARCHAR(500)
 * );
 *
 * Setup:
 * 1. Apply the schema and ensure the application role can SELECT pg_stat_archiver.
 * 2. Configure failure threshold and stale-minute threshold.
 * 3. Configure SMTP credentials through environment variables if email is desired.
 * 4. Authenticate using an account from sb_users.
 * 5. POST /api/wal-alerts/check to evaluate thresholds.
 * 6. GET /api/wal-alerts to inspect persisted alert and notification outcomes.
 *
 * Operational caveats:
 * - Run checks on a schedule using a scheduler or external monitoring system.
 * - Repeated stale checks create repeated alerts; production systems should add
 *   deduplication, alert state transitions, cooldowns and escalation policies.
 * - Counter state updates should be serialized if multiple monitor instances
 *   can execute checks concurrently. Use a row lock or distributed lease.
 * - A counter reset/restart is treated as a baseline; inspect reset time and
 *   instance identity in production to avoid missing events.
 * - Staleness alone does not prove an archive failure when no WAL is expected.
 * - Protect SMTP secrets, use TLS, and restrict alert endpoints to operators.
 */
