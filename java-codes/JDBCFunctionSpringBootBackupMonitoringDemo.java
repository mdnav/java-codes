/*
 * Program 213: Spring Boot PostgreSQL Backup Monitoring and Alerting Demo
 *
 * Java 17+, Spring Boot 3.x:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * This program monitors the backup catalog created by Program 212.
 * It does not create backups; Program 212's scheduler or a separate backup
 * service must populate sb_backup_runs.
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *   backup.monitor.expected-interval-hours=${BACKUP_EXPECTED_INTERVAL_HOURS:26}
 *   backup.monitor.max-duration-minutes=${BACKUP_MAX_DURATION_MINUTES:60}
 *   backup.monitor.max-age-hours=${BACKUP_MAX_AGE_HOURS:26}
 *   backup.monitor.scan-delay-ms=${BACKUP_MONITOR_SCAN_DELAY_MS:60000}
 *
 * Endpoints (HTTP Basic in this learning example):
 *   GET /api/backup-monitor/status
 *   GET /api/backup-monitor/alerts?limit=50
 *   POST /api/backup-monitor/alerts/{alertId}/acknowledge
 *
 * Security: endpoints require an authenticated user. The sample resolves
 * users from sb_users, created by Program 212's registration endpoint.
 *
 * Monitoring checks:
 *   - no completed backup within the configured age window;
 *   - latest backup run failed;
 *   - a RUNNING backup exceeded the maximum duration;
 *   - recent completed backup file sizes and catalog timestamps.
 *
 * Alerts are deduplicated by a stable fingerprint and can be acknowledged.
 * This demo stores alerts in PostgreSQL; it does not send email/SMS/pager
 * notifications. Connect an approved notification provider for that.
 *
 * Production considerations:
 *   - Monitor backup files in object storage as well as catalog rows.
 *   - Verify checksums and perform isolated restore drills.
 *   - Use least-privilege database roles, HTTPS and OIDC/JWT.
 *   - Export metrics to an observability platform and configure escalation.
 */

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@SpringBootApplication
@EnableScheduling
public class JDBCFunctionSpringBootBackupMonitoringDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootBackupMonitoringDemo.class, args);
    }
}

@Configuration
class BackupMonitorSecurityConfiguration {
    @Bean
    UserDetailsService backupMonitorUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) {
                throw new UsernameNotFoundException("User not found.");
            }
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("BACKUP_MONITOR_USER").build();
        };
    }

    @Bean
    SecurityFilterChain backupMonitorSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/backup-monitor/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record BackupMonitorStatus(
        String health,
        Instant checkedAt,
        Instant latestCompletedAt,
        String latestRunStatus,
        Long latestBackupSizeBytes,
        Long latestDurationSeconds,
        long unacknowledgedAlerts,
        String detail) {}

record BackupMonitorAlert(
        long id,
        String fingerprint,
        String severity,
        String message,
        Instant createdAt,
        boolean acknowledged,
        Instant acknowledgedAt,
        String acknowledgedBy) {}

record BackupMonitorSnapshot(
        Instant latestCompletedAt,
        String latestRunStatus,
        Long latestBackupSizeBytes,
        Long latestDurationSeconds,
        Instant oldestRunningAt) {}

@Repository
class BackupMonitorRepository {
    private final JdbcTemplate jdbc;

    BackupMonitorRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public BackupMonitorSnapshot readSnapshot() {
        return jdbc.query("""
                SELECT
                  (SELECT MAX(finished_at) FROM sb_backup_runs
                    WHERE status='COMPLETED') AS latest_completed_at,
                  (SELECT status FROM sb_backup_runs
                    ORDER BY created_at DESC,id DESC LIMIT 1) AS latest_status,
                  (SELECT file_size_bytes FROM sb_backup_runs
                    WHERE status='COMPLETED'
                    ORDER BY finished_at DESC,id DESC LIMIT 1) AS latest_size,
                  (SELECT EXTRACT(EPOCH FROM (finished_at-created_at))::BIGINT
                    FROM sb_backup_runs WHERE status='COMPLETED'
                    ORDER BY finished_at DESC,id DESC LIMIT 1) AS latest_duration,
                  (SELECT MIN(created_at) FROM sb_backup_runs
                    WHERE status='RUNNING') AS oldest_running
                """, rs -> {
            if (!rs.next()) {
                return new BackupMonitorSnapshot(null, null, null, null, null);
            }
            Timestamp completed = rs.getTimestamp("latest_completed_at");
            Timestamp running = rs.getTimestamp("oldest_running");
            long sizeValue = rs.getLong("latest_size");
            Long size = rs.wasNull() ? null : sizeValue;
            long durationValue = rs.getLong("latest_duration");
            Long duration = rs.wasNull() ? null : durationValue;
            return new BackupMonitorSnapshot(
                    completed == null ? null : completed.toInstant(),
                    rs.getString("latest_status"),
                    size, duration,
                    running == null ? null : running.toInstant());
        });
    }

    public void recordAlert(String fingerprint, String severity, String message) {
        jdbc.update("""
                INSERT INTO sb_backup_monitor_alerts
                    (fingerprint,severity,message)
                VALUES (?,?,?)
                ON CONFLICT (fingerprint) WHERE acknowledged_at IS NULL
                DO NOTHING
                """, fingerprint, severity, message);
    }

    public List<BackupMonitorAlert> alerts(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_backup_monitor_alerts
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapAlert(rs), limit);
    }

    public long countOpenAlerts() {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sb_backup_monitor_alerts "
                        + "WHERE acknowledged_at IS NULL", Long.class);
        return count == null ? 0 : count;
    }

    public boolean acknowledge(long id, String username) {
        return jdbc.update("""
                UPDATE sb_backup_monitor_alerts
                SET acknowledged_at=CURRENT_TIMESTAMP,acknowledged_by=?
                WHERE id=? AND acknowledged_at IS NULL
                """, username, id) == 1;
    }

    private BackupMonitorAlert mapAlert(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp acknowledged = rs.getTimestamp("acknowledged_at");
        return new BackupMonitorAlert(
                rs.getLong("id"), rs.getString("fingerprint"),
                rs.getString("severity"), rs.getString("message"),
                created == null ? null : created.toInstant(),
                acknowledged != null,
                acknowledged == null ? null : acknowledged.toInstant(),
                rs.getString("acknowledged_by"));
    }
}

@Service
class BackupMonitoringService {
    private final BackupMonitorRepository repository;
    private final long expectedIntervalHours;
    private final long maxDurationMinutes;
    private volatile BackupMonitorStatus latestStatus;

    BackupMonitoringService(
            BackupMonitorRepository repository,
            @Value("${backup.monitor.expected-interval-hours:26}") long expectedIntervalHours,
            @Value("${backup.monitor.max-duration-minutes:60}") long maxDurationMinutes) {
        this.repository = repository;
        this.expectedIntervalHours = Math.max(1, expectedIntervalHours);
        this.maxDurationMinutes = Math.max(1, maxDurationMinutes);
    }

    @Scheduled(fixedDelayString = "${backup.monitor.scan-delay-ms:60000}")
    public void scan() {
        Instant now = Instant.now();
        BackupMonitorSnapshot snapshot = repository.readSnapshot();
        String health = "HEALTHY";
        String detail = "Backup activity is within configured thresholds.";

        if (snapshot.latestCompletedAt() == null
                || snapshot.latestCompletedAt().isBefore(
                        now.minus(Duration.ofHours(expectedIntervalHours)))) {
            health = "CRITICAL";
            detail = "No completed backup was found within the expected interval.";
            repository.recordAlert("NO_RECENT_COMPLETED_BACKUP", "CRITICAL", detail);
        }

        if ("FAILED".equals(snapshot.latestRunStatus())) {
            health = "CRITICAL";
            detail = "The most recent backup run failed.";
            repository.recordAlert("LATEST_BACKUP_FAILED", "CRITICAL", detail);
        }

        if (snapshot.oldestRunningAt() != null
                && snapshot.oldestRunningAt().isBefore(
                        now.minus(Duration.ofMinutes(maxDurationMinutes)))) {
            health = "WARNING";
            detail = "A backup run has exceeded the maximum expected duration.";
            repository.recordAlert("BACKUP_RUN_OVERDUE", "WARNING", detail);
        }

        Long duration = snapshot.latestDurationSeconds();
        if (duration != null && duration > maxDurationMinutes * 60) {
            repository.recordAlert("BACKUP_DURATION_EXCEEDED", "WARNING",
                    "The latest completed backup exceeded the configured duration.");
            if ("HEALTHY".equals(health)) {
                health = "WARNING";
                detail = "The latest backup completed but exceeded the duration threshold.";
            }
        }

        latestStatus = new BackupMonitorStatus(
                health, now, snapshot.latestCompletedAt(),
                snapshot.latestRunStatus(), snapshot.latestBackupSizeBytes(),
                duration, repository.countOpenAlerts(), detail);
    }

    public BackupMonitorStatus status() {
        BackupMonitorStatus status = latestStatus;
        if (status == null) {
            scan();
            status = latestStatus;
        }
        return status;
    }

    public List<BackupMonitorAlert> alerts(int limit) {
        return repository.alerts(Math.max(1, Math.min(limit, 200)));
    }

    public void acknowledge(long alertId, String username) {
        if (alertId <= 0 || !repository.acknowledge(alertId, username)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Open alert not found.");
        }
    }
}

@RestController
@RequestMapping("/api/backup-monitor")
class BackupMonitoringController {
    private final BackupMonitoringService service;

    BackupMonitoringController(BackupMonitoringService service) {
        this.service = service;
    }

    @GetMapping("/status")
    public BackupMonitorStatus status() {
        return service.status();
    }

    @GetMapping("/alerts")
    public List<BackupMonitorAlert> alerts(
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return service.alerts(limit);
    }

    @PostMapping("/alerts/{alertId}/acknowledge")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void acknowledge(
            @PathVariable long alertId,
            org.springframework.security.core.Authentication authentication) {
        service.acknowledge(alertId, authentication.getName());
    }
}

/*
 * Add to src/main/resources/schema.sql after Program 212's schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_backup_monitor_alerts (
 *   id BIGSERIAL PRIMARY KEY,
 *   fingerprint VARCHAR(120) NOT NULL,
 *   severity VARCHAR(12) NOT NULL
 *     CHECK (severity IN ('INFO','WARNING','CRITICAL')),
 *   message VARCHAR(500) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   acknowledged_at TIMESTAMPTZ,
 *   acknowledged_by VARCHAR(40)
 * );
 *
 * -- Only one active alert per fingerprint; acknowledging it permits a
 * -- subsequent occurrence to create a new alert row.
 * CREATE UNIQUE INDEX IF NOT EXISTS uq_sb_monitor_open_fingerprint
 *   ON sb_backup_monitor_alerts(fingerprint)
 *   WHERE acknowledged_at IS NULL;
 *
 * Test procedure:
 * 1. Run Program 212 and create at least one successful backup.
 * 2. Start this application with the same database and sb_backup_runs table.
 * 3. Authenticate with a user registered by Program 212.
 * 4. GET /api/backup-monitor/status and /api/backup-monitor/alerts.
 * 5. In a test database, lower BACKUP_EXPECTED_INTERVAL_HOURS to trigger a
 *    missing-backup alert, or insert a FAILED run to test failure detection.
 * 6. Acknowledge an alert with POST /api/backup-monitor/alerts/{id}/acknowledge.
 *
 * Limitations:
 * - This is a catalog-based monitor; it does not inspect storage-level files,
 *   verify checksums, or prove that a restore will succeed.
 * - The monitor considers the most recent catalog run status globally.
 * - The fixed alert fingerprints intentionally deduplicate repeated scans
 *   until an operator acknowledges the alert.
 * - For a real system, scope alerts by backup job/database and add alert
 *   delivery, recovery tests, metrics, and operational escalation.
 */
