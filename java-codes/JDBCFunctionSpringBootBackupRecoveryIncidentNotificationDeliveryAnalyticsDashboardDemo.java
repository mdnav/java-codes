/*
 * Program 242: Spring Boot PostgreSQL Backup Recovery Incident Notification
 * Delivery Analytics Dashboard
 *
 * Java 17+, Spring Boot 3.x:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   PostgreSQL JDBC driver (runtime)
 *
 * Configuration:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *
 * APIs (HTTP Basic authenticated):
 *   GET /api/recovery-notification-analytics/overview?days=30
 *   GET /api/recovery-notification-analytics/status-breakdown?days=30
 *   GET /api/recovery-notification-analytics/daily?days=30
 *   GET /api/recovery-notification-analytics/retry-analysis?days=30
 *   GET /api/recovery-notification-analytics/failure-analysis?days=30
 *   GET /api/recovery-notification-analytics/latency?days=30
 *   GET /api/recovery-notification-analytics/top-targets?days=30&limit=10
 *
 * Requires Program 241's sb_recovery_escalation_dispatch_events table and
 * migration columns: attempt_count, next_attempt_at, delivered_at, last_error,
 * created_at, status, target_role, target_username.
 *
 * Analytics definitions:
 *   - Delivery success rate = SENT / all terminal-or-current events in window.
 *   - Retry rate = events with attempt_count > 1 / total events.
 *   - Delivery latency = delivered_at - created_at for SENT events.
 *   - Attempts are dispatch attempts, not proof of inbox receipt or reading.
 *   - Daily series uses event creation date; delivery counts use delivered_at.
 *
 * Read-only reporting: this application does not send, retry, or mutate events.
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

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryIncidentNotificationDeliveryAnalyticsDashboardDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryIncidentNotificationDeliveryAnalyticsDashboardDemo.class,
                args);
    }
}

@Configuration
class NotificationAnalyticsSecurityConfiguration {
    @Bean
    UserDetailsService notificationAnalyticsUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("NOTIFICATION_ANALYTICS_VIEWER").build();
        };
    }

    @Bean
    SecurityFilterChain notificationAnalyticsSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-notification-analytics/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record NotificationAnalyticsOverview(
        int windowDays, long totalEvents, long sent, long pending,
        long claimed, long retrying, long failed, long retriedEvents,
        BigDecimal successRatePercent, BigDecimal retryRatePercent,
        Instant generatedAt) {}

record StatusCount(String status, long eventCount) {}
record DailyNotificationMetric(java.sql.Date eventDate, long createdEvents,
        long deliveredEvents, long failedEvents) {}
record RetryMetric(long attemptNumber, long eventCount) {}
record FailureCategoryMetric(String failureCategory, long eventCount) {}
record DeliveryLatencyMetric(long deliveredCount, BigDecimal averageSeconds,
        BigDecimal medianSeconds, BigDecimal p95Seconds, BigDecimal maximumSeconds) {}
record TargetMetric(String targetRole, String targetUsername, long eventCount,
        long sentCount, long failedCount, BigDecimal successRatePercent) {}

@Repository
class NotificationAnalyticsRepository {
    private final JdbcTemplate jdbc;

    NotificationAnalyticsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    NotificationAnalyticsOverview overview(int days) {
        return jdbc.queryForObject("""
                WITH scoped AS (
                  SELECT status,attempt_count
                  FROM sb_recovery_escalation_dispatch_events
                  WHERE created_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                )
                SELECT COUNT(*) AS total_events,
                  COUNT(*) FILTER (WHERE status='SENT') AS sent,
                  COUNT(*) FILTER (WHERE status='PENDING') AS pending,
                  COUNT(*) FILTER (WHERE status='CLAIMED') AS claimed,
                  COUNT(*) FILTER (WHERE status='RETRY') AS retrying,
                  COUNT(*) FILTER (WHERE status='FAILED') AS failed,
                  COUNT(*) FILTER (WHERE attempt_count>1) AS retried_events,
                  COALESCE(ROUND(100.0 * COUNT(*) FILTER (WHERE status='SENT')
                    / NULLIF(COUNT(*),0),2),0) AS success_rate,
                  COALESCE(ROUND(100.0 * COUNT(*) FILTER (WHERE attempt_count>1)
                    / NULLIF(COUNT(*),0),2),0) AS retry_rate
                FROM scoped
                """, (rs, row) -> new NotificationAnalyticsOverview(days,
                rs.getLong("total_events"), rs.getLong("sent"),
                rs.getLong("pending"), rs.getLong("claimed"),
                rs.getLong("retrying"), rs.getLong("failed"),
                rs.getLong("retried_events"), rs.getBigDecimal("success_rate"),
                rs.getBigDecimal("retry_rate"), Instant.now()), days);
    }

    List<StatusCount> statusBreakdown(int days) {
        return jdbc.query("""
                SELECT status,COUNT(*) AS event_count
                FROM sb_recovery_escalation_dispatch_events
                WHERE created_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                GROUP BY status ORDER BY event_count DESC,status
                """, (rs, row) -> new StatusCount(rs.getString("status"),
                rs.getLong("event_count")), days);
    }

    List<DailyNotificationMetric> daily(int days) {
        return jdbc.query("""
                SELECT created_day AS event_date,
                       SUM(created_count) AS created_events,
                       SUM(delivered_count) AS delivered_events,
                       SUM(failed_count) AS failed_events
                FROM (
                  SELECT created_at::date AS created_day,COUNT(*) AS created_count,
                         0::bigint AS delivered_count,0::bigint AS failed_count
                  FROM sb_recovery_escalation_dispatch_events
                  WHERE created_at >= CURRENT_DATE - (? * INTERVAL '1 day')
                  GROUP BY created_at::date
                  UNION ALL
                  SELECT delivered_at::date AS created_day,0::bigint,
                         COUNT(*) AS delivered_count,0::bigint
                  FROM sb_recovery_escalation_dispatch_events
                  WHERE delivered_at >= CURRENT_DATE - (? * INTERVAL '1 day')
                  GROUP BY delivered_at::date
                  UNION ALL
                  SELECT updated_at::date AS created_day,0::bigint,0::bigint,
                         COUNT(*) AS failed_count
                  FROM sb_recovery_escalation_dispatch_events
                  WHERE status='FAILED'
                    AND updated_at >= CURRENT_DATE - (? * INTERVAL '1 day')
                  GROUP BY updated_at::date
                ) daily_parts
                GROUP BY created_day ORDER BY created_day
                """, (rs, row) -> new DailyNotificationMetric(
                rs.getDate("event_date"), rs.getLong("created_events"),
                rs.getLong("delivered_events"), rs.getLong("failed_events")),
                days, days, days);
    }

    List<RetryMetric> retryAnalysis(int days) {
        return jdbc.query("""
                SELECT attempt_count AS attempt_number,COUNT(*) AS event_count
                FROM sb_recovery_escalation_dispatch_events
                WHERE created_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                GROUP BY attempt_count ORDER BY attempt_count
                """, (rs, row) -> new RetryMetric(rs.getLong("attempt_number"),
                rs.getLong("event_count")), days);
    }

    List<FailureCategoryMetric> failureAnalysis(int days) {
        return jdbc.query("""
                SELECT CASE
                  WHEN last_error IS NULL OR BTRIM(last_error)='' THEN 'UNSPECIFIED'
                  WHEN last_error ILIKE '%authentication%' OR last_error ILIKE '%535%' THEN 'SMTP_AUTHENTICATION'
                  WHEN last_error ILIKE '%connect%' OR last_error ILIKE '%timeout%' THEN 'SMTP_CONNECTIVITY_OR_TIMEOUT'
                  WHEN last_error ILIKE '%recipient%' OR last_error ILIKE '%address%' THEN 'RECIPIENT_CONFIGURATION'
                  WHEN last_error ILIKE '%mail%' OR last_error ILIKE '%smtp%' THEN 'SMTP_DELIVERY'
                  ELSE 'OTHER'
                END AS failure_category,
                COUNT(*) AS event_count
                FROM sb_recovery_escalation_dispatch_events
                WHERE status='FAILED'
                  AND updated_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                GROUP BY failure_category ORDER BY event_count DESC
                """, (rs, row) -> new FailureCategoryMetric(
                rs.getString("failure_category"), rs.getLong("event_count")), days);
    }

    DeliveryLatencyMetric latency(int days) {
        return jdbc.queryForObject("""
                WITH durations AS (
                  SELECT EXTRACT(EPOCH FROM (delivered_at-created_at)) AS seconds
                  FROM sb_recovery_escalation_dispatch_events
                  WHERE status='SENT' AND delivered_at IS NOT NULL
                    AND created_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                    AND delivered_at >= created_at
                )
                SELECT COUNT(*) AS delivered_count,
                  COALESCE(ROUND(AVG(seconds)::numeric,2),0) AS average_seconds,
                  COALESCE(ROUND((PERCENTILE_CONT(0.5) WITHIN GROUP
                    (ORDER BY seconds))::numeric,2),0) AS median_seconds,
                  COALESCE(ROUND((PERCENTILE_CONT(0.95) WITHIN GROUP
                    (ORDER BY seconds))::numeric,2),0) AS p95_seconds,
                  COALESCE(ROUND(MAX(seconds)::numeric,2),0) AS maximum_seconds
                FROM durations
                """, (rs, row) -> new DeliveryLatencyMetric(
                rs.getLong("delivered_count"), rs.getBigDecimal("average_seconds"),
                rs.getBigDecimal("median_seconds"), rs.getBigDecimal("p95_seconds"),
                rs.getBigDecimal("maximum_seconds")), days);
    }

    List<TargetMetric> topTargets(int days, int limit) {
        return jdbc.query("""
                SELECT target_role,COALESCE(target_username,'(unassigned)') AS target_username,
                  COUNT(*) AS event_count,
                  COUNT(*) FILTER (WHERE status='SENT') AS sent_count,
                  COUNT(*) FILTER (WHERE status='FAILED') AS failed_count,
                  COALESCE(ROUND(100.0 * COUNT(*) FILTER (WHERE status='SENT')
                    / NULLIF(COUNT(*),0),2),0) AS success_rate
                FROM sb_recovery_escalation_dispatch_events
                WHERE created_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                GROUP BY target_role,target_username
                ORDER BY event_count DESC,target_role,target_username
                LIMIT ?
                """, (rs, row) -> new TargetMetric(rs.getString("target_role"),
                rs.getString("target_username"), rs.getLong("event_count"),
                rs.getLong("sent_count"), rs.getLong("failed_count"),
                rs.getBigDecimal("success_rate")), days, limit);
    }
}

@Service
class NotificationAnalyticsService {
    private final NotificationAnalyticsRepository repository;

    NotificationAnalyticsService(NotificationAnalyticsRepository repository) {
        this.repository = repository;
    }

    NotificationAnalyticsOverview overview(int days) {
        return repository.overview(validateDays(days));
    }

    List<StatusCount> statusBreakdown(int days) {
        return repository.statusBreakdown(validateDays(days));
    }

    List<DailyNotificationMetric> daily(int days) {
        return repository.daily(validateDays(days));
    }

    List<RetryMetric> retryAnalysis(int days) {
        return repository.retryAnalysis(validateDays(days));
    }

    List<FailureCategoryMetric> failureAnalysis(int days) {
        return repository.failureAnalysis(validateDays(days));
    }

    DeliveryLatencyMetric latency(int days) {
        return repository.latency(validateDays(days));
    }

    List<TargetMetric> topTargets(int days, int limit) {
        if (limit < 1 || limit > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "limit must be between 1 and 100.");
        }
        return repository.topTargets(validateDays(days), limit);
    }

    private static int validateDays(int days) {
        if (days < 1 || days > 365) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "days must be between 1 and 365.");
        }
        return days;
    }
}

@RestController
@RequestMapping("/api/recovery-notification-analytics")
class NotificationAnalyticsController {
    private final NotificationAnalyticsService service;

    NotificationAnalyticsController(NotificationAnalyticsService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    NotificationAnalyticsOverview overview(
            @RequestParam(defaultValue = "30") int days) {
        return service.overview(days);
    }

    @GetMapping("/status-breakdown")
    List<StatusCount> statusBreakdown(
            @RequestParam(defaultValue = "30") int days) {
        return service.statusBreakdown(days);
    }

    @GetMapping("/daily")
    List<DailyNotificationMetric> daily(
            @RequestParam(defaultValue = "30") int days) {
        return service.daily(days);
    }

    @GetMapping("/retry-analysis")
    List<RetryMetric> retryAnalysis(
            @RequestParam(defaultValue = "30") int days) {
        return service.retryAnalysis(days);
    }

    @GetMapping("/failure-analysis")
    List<FailureCategoryMetric> failureAnalysis(
            @RequestParam(defaultValue = "30") int days) {
        return service.failureAnalysis(days);
    }

    @GetMapping("/latency")
    DeliveryLatencyMetric latency(
            @RequestParam(defaultValue = "30") int days) {
        return service.latency(days);
    }

    @GetMapping("/top-targets")
    List<TargetMetric> topTargets(
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(defaultValue = "10") int limit) {
        return service.topTargets(days, limit);
    }
}

/*
 * Recommended indexes (run once; PostgreSQL):
 *
 * CREATE INDEX IF NOT EXISTS idx_dispatch_analytics_created
 *   ON sb_recovery_escalation_dispatch_events(created_at,status);
 *
 * CREATE INDEX IF NOT EXISTS idx_dispatch_analytics_delivered
 *   ON sb_recovery_escalation_dispatch_events(delivered_at)
 *   WHERE delivered_at IS NOT NULL;
 *
 * CREATE INDEX IF NOT EXISTS idx_dispatch_analytics_failed
 *   ON sb_recovery_escalation_dispatch_events(updated_at)
 *   WHERE status='FAILED';
 *
 * Important interpretation and production notes:
 * - Failure categories are heuristic classifications of last_error text,
 *   not definitive diagnoses. Do not expose raw last_error to dashboard users.
 * - The status breakdown is a snapshot of current event states, not a
 *   historical state-transition chart.
 * - Daily created/delivered/failed series use different timestamps and can
 *   legitimately differ by day; they are not a funnel for same-day events.
 * - A retry count is attempt_count > 1. It does not measure SMTP provider
 *   internal retries.
 * - Delivery latency measures application queue age until SMTP send returned
 *   successfully; it does not measure recipient inbox arrival or reading.
 * - Add a dedicated append-only delivery-attempt table for accurate attempt
 *   histories and time-series failure transitions.
 * - Use a read replica or materialized views for high-volume analytics.
 * - Restrict access to operational roles and avoid returning email addresses,
 *   credentials, or unredacted error payloads.
 */
