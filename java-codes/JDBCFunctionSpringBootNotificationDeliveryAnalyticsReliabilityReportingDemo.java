/*
 * Program 250: Notification Delivery Analytics & Reliability Reporting
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * Reads the retry schema shared by Programs 248 and 249:
 *   sb_notification_retry_jobs
 *   sb_notification_retry_attempts
 *   sb_notification_retry_reconciliation_audit (optional endpoint)
 *
 * Metrics are retry-workflow metrics, not proof of end-to-end email delivery.
 * A SUCCEEDED retry job means its worker reported SENT. Provider-level
 * latency/availability cannot be measured without provider telemetry.
 *
 * Configure APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD_BCRYPT.
 * Example: GET /api/notification-analytics/overview?hours=24
 *
 * Production notes: use Flyway/Liquibase, TLS, role-based access, a read-only
 * database account, and restrict reporting endpoints to authorized operators.
 */
package demo.notifications.analytics;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.beans.factory.annotation.Value;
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
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
public class JDBCFunctionSpringBootNotificationDeliveryAnalyticsReliabilityReportingDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationDeliveryAnalyticsReliabilityReportingDemo.class, args);
    }
}

@Configuration
class AnalyticsSecurityConfiguration {
    @Bean
    PasswordEncoder analyticsPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService analyticsUsers(
            PasswordEncoder encoder,
            @Value("${APP_ADMIN_USERNAME:operator}") String username,
            @Value("${APP_ADMIN_PASSWORD_BCRYPT:}") String passwordHash) {
        if (passwordHash == null || !passwordHash.startsWith("$2")) {
            throw new IllegalStateException("Set APP_ADMIN_PASSWORD_BCRYPT to a BCrypt hash.");
        }
        return new InMemoryUserDetailsManager(
            User.withUsername(username).password(passwordHash).roles("OPERATOR", "ANALYST").build());
    }

    @Bean
    SecurityFilterChain analyticsSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
            .httpBasic(Customizer.withDefaults())
            .build();
    }
}

@Repository
class NotificationAnalyticsRepository {
    private final JdbcTemplate jdbc;

    NotificationAnalyticsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    OverviewMetrics overview(int hours) {
        Map<String, Object> row = jdbc.queryForMap("""
            SELECT
              COUNT(*) AS total_jobs,
              COUNT(*) FILTER (WHERE state='SUCCEEDED') AS succeeded,
              COUNT(*) FILTER (WHERE state='SCHEDULED') AS scheduled,
              COUNT(*) FILTER (WHERE state='CLAIMED') AS claimed,
              COUNT(*) FILTER (WHERE state='EXHAUSTED') AS exhausted,
              COUNT(*) FILTER (WHERE state='UNKNOWN') AS unknown,
              COUNT(*) FILTER (WHERE state='CANCELLED') AS cancelled,
              COUNT(*) FILTER (WHERE state='SCHEDULED' AND next_attempt_at <= NOW()) AS due_now,
              COALESCE(SUM(attempt_count),0) AS attempts_started,
              COUNT(*) FILTER (WHERE created_at >= NOW() - (? * INTERVAL '1 hour')) AS jobs_created_in_window,
              COUNT(*) FILTER (WHERE updated_at >= NOW() - (? * INTERVAL '1 hour')
                                AND state='SUCCEEDED') AS jobs_succeeded_in_window
            FROM sb_notification_retry_jobs
            """, hours, hours);

        long succeeded = n(row, "succeeded");
        long terminal = succeeded + n(row, "exhausted") + n(row, "cancelled");
        BigDecimal successRate = terminal == 0 ? BigDecimal.ZERO :
            BigDecimal.valueOf(succeeded * 100.0 / terminal).setScale(2, java.math.RoundingMode.HALF_UP);

        return new OverviewMetrics(n(row, "total_jobs"), succeeded, n(row, "scheduled"),
            n(row, "claimed"), n(row, "exhausted"), n(row, "unknown"), n(row, "cancelled"),
            n(row, "due_now"), n(row, "attempts_started"), n(row, "jobs_created_in_window"),
            n(row, "jobs_succeeded_in_window"), successRate, hours, Instant.now());
    }

    private long n(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    List<DailyTrend> dailyTrend(int days) {
        return jdbc.query("""
            SELECT date_trunc('day', created_at) AS bucket,
                   COUNT(*) AS jobs_created,
                   COUNT(*) FILTER (WHERE state='SUCCEEDED') AS currently_succeeded,
                   COUNT(*) FILTER (WHERE state='EXHAUSTED') AS currently_exhausted,
                   COUNT(*) FILTER (WHERE state='UNKNOWN') AS currently_unknown
            FROM sb_notification_retry_jobs
            WHERE created_at >= NOW() - (? * INTERVAL '1 day')
            GROUP BY date_trunc('day', created_at)
            ORDER BY bucket
            """, (rs, row) -> new DailyTrend(
                rs.getTimestamp("bucket").toInstant(), rs.getLong("jobs_created"),
                rs.getLong("currently_succeeded"), rs.getLong("currently_exhausted"),
                rs.getLong("currently_unknown")), days);
    }

    List<FailureCategoryMetric> failureCategories(int hours) {
        return jdbc.query("""
            SELECT failure_category, COUNT(*) AS job_count,
                   COUNT(*) FILTER (WHERE state='EXHAUSTED') AS exhausted_count,
                   COUNT(*) FILTER (WHERE state='UNKNOWN') AS unknown_count
            FROM sb_notification_retry_jobs
            WHERE updated_at >= NOW() - (? * INTERVAL '1 hour')
            GROUP BY failure_category
            ORDER BY job_count DESC, failure_category
            """, (rs, row) -> new FailureCategoryMetric(
                rs.getString("failure_category"), rs.getLong("job_count"),
                rs.getLong("exhausted_count"), rs.getLong("unknown_count")), hours);
    }

    List<AttemptOutcomeMetric> attemptOutcomes(int hours) {
        return jdbc.query("""
            SELECT outcome, COUNT(*) AS attempt_count,
                   COUNT(*) FILTER (WHERE finished_at IS NOT NULL) AS completed_count
            FROM sb_notification_retry_attempts
            WHERE started_at >= NOW() - (? * INTERVAL '1 hour')
            GROUP BY outcome
            ORDER BY attempt_count DESC
            """, (rs, row) -> new AttemptOutcomeMetric(
                rs.getString("outcome"), rs.getLong("attempt_count"),
                rs.getLong("completed_count")), hours);
    }

    RetryDistribution retryDistribution(int hours) {
        Map<String, Object> row = jdbc.queryForMap("""
            SELECT
              COUNT(*) FILTER (WHERE attempt_count=0) AS zero_attempts,
              COUNT(*) FILTER (WHERE attempt_count=1) AS one_attempt,
              COUNT(*) FILTER (WHERE attempt_count=2) AS two_attempts,
              COUNT(*) FILTER (WHERE attempt_count BETWEEN 3 AND 5) AS three_to_five,
              COUNT(*) FILTER (WHERE attempt_count > 5) AS above_five
            FROM sb_notification_retry_jobs
            WHERE created_at >= NOW() - (? * INTERVAL '1 hour')
            """, hours);
        return new RetryDistribution(n(row, "zero_attempts"), n(row, "one_attempt"),
            n(row, "two_attempts"), n(row, "three_to_five"), n(row, "above_five"));
    }

    LatencyMetrics attemptDuration(int hours) {
        Map<String, Object> row = jdbc.queryForMap("""
            SELECT COUNT(*) AS measured_attempts,
              COALESCE(AVG(EXTRACT(EPOCH FROM (finished_at-started_at))),0) AS average_seconds,
              COALESCE(percentile_cont(0.50) WITHIN GROUP
                (ORDER BY EXTRACT(EPOCH FROM (finished_at-started_at))),0) AS p50_seconds,
              COALESCE(percentile_cont(0.95) WITHIN GROUP
                (ORDER BY EXTRACT(EPOCH FROM (finished_at-started_at))),0) AS p95_seconds
            FROM sb_notification_retry_attempts
            WHERE finished_at IS NOT NULL
              AND started_at >= NOW() - (? * INTERVAL '1 hour')
            """, hours);
        return new LatencyMetrics(n(row, "measured_attempts"),
            decimal(row, "average_seconds"), decimal(row, "p50_seconds"),
            decimal(row, "p95_seconds"),
            "Worker attempt duration, not provider delivery latency.");
    }

    private BigDecimal decimal(Map<String, Object> row, String key) {
        return new BigDecimal(row.get(key).toString()).setScale(2, java.math.RoundingMode.HALF_UP);
    }

    List<RecentRiskJob> recentRisks(int limit) {
        return jdbc.query("""
            SELECT id, source_dispatch_event_id, state, failure_category,
                   attempt_count, max_attempts, last_error, updated_at
            FROM sb_notification_retry_jobs
            WHERE state IN ('UNKNOWN','EXHAUSTED')
            ORDER BY updated_at DESC
            LIMIT ?
            """, (rs, row) -> new RecentRiskJob(
                rs.getLong("id"), rs.getString("source_dispatch_event_id"),
                rs.getString("state"), rs.getString("failure_category"),
                rs.getInt("attempt_count"), rs.getInt("max_attempts"),
                rs.getString("last_error"), rs.getTimestamp("updated_at").toInstant()), limit);
    }
}

@Service
class NotificationAnalyticsService {
    private final NotificationAnalyticsRepository repository;

    NotificationAnalyticsService(NotificationAnalyticsRepository repository) {
        this.repository = repository;
    }

    OverviewMetrics overview(int hours) {
        return repository.overview(hours);
    }

    List<DailyTrend> trends(int days) {
        return repository.dailyTrend(days);
    }

    List<FailureCategoryMetric> failures(int hours) {
        return repository.failureCategories(hours);
    }

    List<AttemptOutcomeMetric> outcomes(int hours) {
        return repository.attemptOutcomes(hours);
    }

    RetryDistribution distribution(int hours) {
        return repository.retryDistribution(hours);
    }

    LatencyMetrics latency(int hours) {
        return repository.attemptDuration(hours);
    }

    List<RecentRiskJob> risks(int limit) {
        return repository.recentRisks(limit);
    }
}

@RestController
@RequestMapping("/api/notification-analytics")
class NotificationAnalyticsController {
    private final NotificationAnalyticsService service;

    NotificationAnalyticsController(NotificationAnalyticsService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    OverviewMetrics overview(@RequestParam(defaultValue = "24") @Min(1) @Max(2160) int hours) {
        return service.overview(hours);
    }

    @GetMapping("/trends/daily")
    List<DailyTrend> trends(@RequestParam(defaultValue = "30") @Min(1) @Max(365) int days) {
        return service.trends(days);
    }

    @GetMapping("/failures")
    List<FailureCategoryMetric> failures(
            @RequestParam(defaultValue = "168") @Min(1) @Max(2160) int hours) {
        return service.failures(hours);
    }

    @GetMapping("/attempt-outcomes")
    List<AttemptOutcomeMetric> outcomes(
            @RequestParam(defaultValue = "168") @Min(1) @Max(2160) int hours) {
        return service.outcomes(hours);
    }

    @GetMapping("/retry-distribution")
    RetryDistribution distribution(
            @RequestParam(defaultValue = "168") @Min(1) @Max(2160) int hours) {
        return service.distribution(hours);
    }

    @GetMapping("/attempt-duration")
    LatencyMetrics latency(
            @RequestParam(defaultValue = "168") @Min(1) @Max(2160) int hours) {
        return service.latency(hours);
    }

    @GetMapping("/risk-jobs")
    List<RecentRiskJob> risks(@RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
        return service.risks(limit);
    }
}

record OverviewMetrics(long totalJobs, long succeeded, long scheduled, long claimed,
                       long exhausted, long unknown, long cancelled, long dueNow,
                       long attemptsStarted, long jobsCreatedInWindow,
                       long jobsSucceededInWindow, BigDecimal terminalSuccessRatePercent,
                       int windowHours, Instant generatedAt) {}

record DailyTrend(Instant day, long jobsCreated, long currentlySucceeded,
                  long currentlyExhausted, long currentlyUnknown) {}

record FailureCategoryMetric(String failureCategory, long jobCount,
                             long exhaustedCount, long unknownCount) {}

record AttemptOutcomeMetric(String outcome, long attemptCount, long completedCount) {}

record RetryDistribution(long zeroAttempts, long oneAttempt, long twoAttempts,
                         long threeToFiveAttempts, long aboveFiveAttempts) {}

record LatencyMetrics(long measuredAttempts, BigDecimal averageSeconds,
                      BigDecimal p50Seconds, BigDecimal p95Seconds, String interpretation) {}

record RecentRiskJob(long id, String sourceDispatchEventId, String state,
                     String failureCategory, int attemptCount, int maxAttempts,
                     String lastError, Instant updatedAt) {}
