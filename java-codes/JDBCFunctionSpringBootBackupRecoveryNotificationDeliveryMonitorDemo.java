/*
 * Program 234: Spring Boot PostgreSQL Backup Recovery Notification Delivery Monitor
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   PostgreSQL JDBC driver (runtime)
 *
 * Configuration:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *
 * Monitors delivery rows written by Program 233. Provides:
 *   - delivery counts by status and time window;
 *   - sent/failed rates and average delivery latency;
 *   - retry queue and exhausted-retry counts;
 *   - failure summaries grouped by sanitized error text;
 *   - recent delivery records with bounded pagination.
 *
 * APIs (HTTP Basic authentication):
 *   GET /api/recovery-notification-monitor/summary?from=...&to=...
 *   GET /api/recovery-notification-monitor/failures?from=...&to=...
 *   GET /api/recovery-notification-monitor/recent?limit=50
 *
 * Existing tables expected:
 *   sb_users(username,password_hash)
 *   sb_recovery_notification_deliveries (Program 233)
 *
 * No new tables are required. This is read-only monitoring; it does not send,
 * retry, modify, or delete notifications. Metrics reflect stored delivery
 * rows and should not be interpreted as proof of inbox delivery.
 */

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryNotificationDeliveryMonitorDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryNotificationDeliveryMonitorDemo.class,
                args);
    }
}

@Configuration
class RecoveryNotificationMonitorSecurityConfiguration {
    @Bean
    UserDetailsService recoveryNotificationMonitorUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_NOTIFICATION_MONITOR").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryNotificationMonitorSecurity(HttpSecurity http)
            throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-notification-monitor/**")
                        .authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record NotificationDeliverySummary(
        Instant from, Instant to, long total, long sent, long failed,
        long pending, long retryEligible, long retryExhausted,
        Double sentRatePercent, Double failedRatePercent,
        Double averageLatencySeconds, Instant generatedAt) {}

record NotificationFailureGroup(String errorSummary, long occurrences,
                                Instant firstFailure, Instant latestFailure) {}

record NotificationDeliveryView(long id, long alertId, String recipient,
                                String status, int attempts, int maxAttempts,
                                String lastError, Instant createdAt,
                                Instant updatedAt, Instant sentAt,
                                Instant nextAttemptAt) {}

@Repository
class RecoveryNotificationMonitorRepository {
    private final JdbcTemplate jdbc;

    RecoveryNotificationMonitorRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    NotificationDeliverySummary summary(Instant from, Instant to) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS total,
                  COUNT(*) FILTER (WHERE status='SENT') AS sent,
                  COUNT(*) FILTER (WHERE status='FAILED') AS failed,
                  COUNT(*) FILTER (WHERE status='PENDING') AS pending,
                  COUNT(*) FILTER (WHERE status='FAILED'
                    AND attempts < max_attempts
                    AND next_attempt_at IS NOT NULL
                    AND next_attempt_at <= CURRENT_TIMESTAMP) AS retry_eligible,
                  COUNT(*) FILTER (WHERE status='FAILED'
                    AND attempts >= max_attempts) AS retry_exhausted,
                  AVG(EXTRACT(EPOCH FROM (sent_at-created_at)))
                    FILTER (WHERE status='SENT' AND sent_at IS NOT NULL)
                    AS avg_latency
                FROM sb_recovery_notification_deliveries
                WHERE created_at >= ? AND created_at < ?
                """, (rs, row) -> {
            long total = rs.getLong("total");
            long sent = rs.getLong("sent");
            long failed = rs.getLong("failed");
            long pending = rs.getLong("pending");
            long retryEligible = rs.getLong("retry_eligible");
            long retryExhausted = rs.getLong("retry_exhausted");
            double avg = rs.getDouble("avg_latency");
            Double latency = rs.wasNull() ? null : avg;
            return new NotificationDeliverySummary(from, to, total, sent, failed,
                    pending, retryEligible, retryExhausted,
                    rate(sent, total), rate(failed, total), latency, Instant.now());
        }, Timestamp.from(from), Timestamp.from(to));
    }

    List<NotificationFailureGroup> failures(Instant from, Instant to, int limit) {
        return jdbc.query("""
                SELECT COALESCE(NULLIF(last_error,''),'Unspecified delivery failure')
                    AS error_summary,
                    COUNT(*) AS occurrences,
                    MIN(updated_at) AS first_failure,
                    MAX(updated_at) AS latest_failure
                FROM sb_recovery_notification_deliveries
                WHERE status='FAILED' AND updated_at >= ? AND updated_at < ?
                GROUP BY COALESCE(NULLIF(last_error,''),'Unspecified delivery failure')
                ORDER BY occurrences DESC,latest_failure DESC
                LIMIT ?
                """, (rs, row) -> new NotificationFailureGroup(
                rs.getString("error_summary"), rs.getLong("occurrences"),
                rs.getTimestamp("first_failure").toInstant(),
                rs.getTimestamp("latest_failure").toInstant()),
                Timestamp.from(from), Timestamp.from(to), limit);
    }

    List<NotificationDeliveryView> recent(int limit) {
        return jdbc.query("""
                SELECT id,alert_id,recipient,status,attempts,max_attempts,last_error,
                       created_at,updated_at,sent_at,next_attempt_at
                FROM sb_recovery_notification_deliveries
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> new NotificationDeliveryView(
                rs.getLong("id"), rs.getLong("alert_id"), rs.getString("recipient"),
                rs.getString("status"), rs.getInt("attempts"), rs.getInt("max_attempts"),
                rs.getString("last_error"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                instant(rs.getTimestamp("sent_at")),
                instant(rs.getTimestamp("next_attempt_at"))), limit);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static Double rate(long count, long total) {
        return total == 0 ? null : Math.round(count * 10000.0 / total) / 100.0;
    }
}

@Service
class RecoveryNotificationMonitorService {
    private final RecoveryNotificationMonitorRepository repository;

    RecoveryNotificationMonitorService(RecoveryNotificationMonitorRepository repository) {
        this.repository = repository;
    }

    NotificationDeliverySummary summary(Instant from, Instant to) {
        validateWindow(from, to);
        return repository.summary(from, to);
    }

    List<NotificationFailureGroup> failures(Instant from, Instant to, int limit) {
        validateWindow(from, to);
        return repository.failures(from, to, Math.max(1, Math.min(limit, 100)));
    }

    List<NotificationDeliveryView> recent(int limit) {
        return repository.recent(Math.max(1, Math.min(limit, 200)));
    }

    private static void validateWindow(Instant from, Instant to) {
        if (from == null || to == null || !to.isAfter(from)
                || Duration.between(from, to).compareTo(Duration.ofDays(366)) > 0
                || to.isAfter(Instant.now().plusSeconds(86400))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Provide a valid time window no longer than 366 days.");
        }
    }
}

@RestController
@RequestMapping("/api/recovery-notification-monitor")
class RecoveryNotificationMonitorController {
    private final RecoveryNotificationMonitorService service;

    RecoveryNotificationMonitorController(RecoveryNotificationMonitorService service) {
        this.service = service;
    }

    @GetMapping("/summary")
    NotificationDeliverySummary summary(@RequestParam Instant from,
            @RequestParam Instant to) {
        return service.summary(from, to);
    }

    @GetMapping("/failures")
    List<NotificationFailureGroup> failures(@RequestParam Instant from,
            @RequestParam Instant to,
            @RequestParam(defaultValue = "20") int limit) {
        return service.failures(from, to, limit);
    }

    @GetMapping("/recent")
    List<NotificationDeliveryView> recent(
            @RequestParam(defaultValue = "50") int limit) {
        return service.recent(limit);
    }
}

/*
 * Example:
 * GET /api/recovery-notification-monitor/summary
 *   ?from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z
 *
 * Schema compatibility:
 * Program 233 delivery table should contain:
 *   id, alert_id, recipient, status, attempts, max_attempts, last_error,
 *   created_at, updated_at, sent_at, next_attempt_at.
 *
 * Operational interpretation:
 * - SENT means the configured mail sender accepted the send operation; it
 *   does not confirm final inbox delivery or recipient visibility.
 * - Average latency is measured from delivery-row creation to successful send.
 * - Retry-eligible counts failed rows whose next_attempt_at is due and whose
 *   attempt budget remains. This sample does not claim that a worker is active.
 * - Failure grouping uses the stored error text. Normalize error signatures
 *   before persistence in production to avoid high-cardinality groups.
 * - Restrict recipient and error visibility with role-based access controls.
 * - Add tenant scoping, pagination cursors, retention controls, and tests.
 */
