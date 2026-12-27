/*
 * Program 257: Notification Delivery Analytics and Reporting Engine
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * Read-only analytics over Program 254 workflow records, Program 254 event
 * history, and Program 256 SLA alerts. This service creates no delivery state
 * changes and never retries, dispatches, or reconciles notifications.
 *
 * Metrics:
 * - workflow volume and current state distribution
 * - sent/failed/unknown rates for a selected creation-time window
 * - daily delivery trend
 * - provider-level workflow outcome summary
 * - retry and attempt distribution (workflow attempt_count)
 * - SLA alert severity/status distribution
 *
 * Note: Workflow state RETRY_REQUIRED / DEAD_LETTER_REQUIRED are handoff
 * states, not proof that a retry or DLQ operation has completed. This report
 * uses the source workflow creation timestamp for the selected time window.
 *
 * Configure APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD_BCRYPT.
 * GET /api/notification-analytics/overview?days=30
 * GET /api/notification-analytics/daily?days=30
 * GET /api/notification-analytics/providers?days=30
 * GET /api/notification-analytics/attempts?days=30
 * GET /api/notification-analytics/sla?days=30
 *
 * Production: use migrations, read replica/warehouse for high volume,
 * tenant scoping, metric definitions reviewed by operations, and retention.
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
import org.springframework.validation.annotation.Validated;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@SpringBootApplication
public class JDBCFunctionSpringBootNotificationDeliveryAnalyticsReportingEngineDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationDeliveryAnalyticsReportingEngineDemo.class, args);
    }
}

@Configuration
class NotificationAnalyticsSecurityConfiguration {
    @Bean
    PasswordEncoder notificationAnalyticsPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService notificationAnalyticsUsers(
            PasswordEncoder encoder,
            @Value("${APP_ADMIN_USERNAME:operator}") String username,
            @Value("${APP_ADMIN_PASSWORD_BCRYPT:}") String passwordHash) {
        if (passwordHash == null || !passwordHash.startsWith("$2")) {
            throw new IllegalStateException("Set APP_ADMIN_PASSWORD_BCRYPT to a BCrypt hash.");
        }
        return new InMemoryUserDetailsManager(
            User.withUsername(username).password(passwordHash).roles("ANALYST").build());
    }

    @Bean
    CorsConfigurationSource notificationAnalyticsCorsConfiguration(
            @Value("${DASHBOARD_ORIGIN:http://localhost:5173}") String dashboardOrigin) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(List.of(dashboardOrigin));
        cors.setAllowedMethods(List.of("GET", "OPTIONS"));
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        cors.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/notification-analytics/**", cors);
        return source;
    }

    @Bean
    SecurityFilterChain notificationAnalyticsSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .cors(Customizer.withDefaults())
            .authorizeHttpRequests(auth -> auth.anyRequest().hasRole("ANALYST"))
            .httpBasic(Customizer.withDefaults()).build();
    }
}

@Repository
class NotificationAnalyticsRepository {
    private final JdbcTemplate jdbc;

    NotificationAnalyticsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    OverviewReport overview(int days) {
        Map<String,Object> row = jdbc.queryForMap("""
            SELECT COUNT(*) AS total,
              COUNT(*) FILTER (WHERE state='SENT') AS sent,
              COUNT(*) FILTER (WHERE state='UNKNOWN') AS unknown_count,
              COUNT(*) FILTER (WHERE state='RETRY_REQUIRED') AS retry_required,
              COUNT(*) FILTER (WHERE state='DEAD_LETTER_REQUIRED') AS dlq_required,
              COUNT(*) FILTER (WHERE state='CLAIMED') AS claimed,
              COUNT(*) FILTER (WHERE state='READY') AS ready,
              COUNT(*) FILTER (WHERE state='ROUTING_REQUIRED') AS routing_required,
              COUNT(*) FILTER (WHERE state='CANCELLED') AS cancelled,
              COUNT(*) FILTER (WHERE state IN ('SENT','UNKNOWN','RETRY_REQUIRED',
                    'DEAD_LETTER_REQUIRED','CANCELLED')) AS terminal_or_handoff,
              COALESCE(SUM(attempt_count),0) AS total_attempts,
              COUNT(*) FILTER (WHERE attempt_count>1) AS retried_workflows,
              ROUND(100.0*COUNT(*) FILTER (WHERE state='SENT')/
                NULLIF(COUNT(*) FILTER (WHERE state IN
                  ('SENT','UNKNOWN','RETRY_REQUIRED','DEAD_LETTER_REQUIRED')),0),2) AS sent_rate
            FROM sb_notification_delivery_workflows
            WHERE created_at >= NOW()-(? * INTERVAL '1 day')
            """,days);
        return new OverviewReport(days,n(row,"total"),n(row,"sent"),n(row,"unknown_count"),
            n(row,"retry_required"),n(row,"dlq_required"),n(row,"claimed"),n(row,"ready"),
            n(row,"routing_required"),n(row,"cancelled"),n(row,"total_attempts"),
            n(row,"retried_workflows"),decimal(row,"sent_rate"),Instant.now());
    }

    List<DailyReport> daily(int days) {
        return jdbc.query("""
            SELECT DATE(created_at) AS report_date,COUNT(*) AS total,
              COUNT(*) FILTER (WHERE state='SENT') AS sent,
              COUNT(*) FILTER (WHERE state='UNKNOWN') AS unknown_count,
              COUNT(*) FILTER (WHERE state='RETRY_REQUIRED') AS retry_required,
              COUNT(*) FILTER (WHERE state='DEAD_LETTER_REQUIRED') AS dlq_required
            FROM sb_notification_delivery_workflows
            WHERE created_at >= NOW()-(? * INTERVAL '1 day')
            GROUP BY DATE(created_at) ORDER BY report_date
            """,(rs,row) -> new DailyReport(
                rs.getDate("report_date").toLocalDate().toString(),n(rs,"total"),
                n(rs,"sent"),n(rs,"unknown_count"),n(rs,"retry_required"),n(rs,"dlq_required")),days);
    }

    List<ProviderReport> providers(int days) {
        return jdbc.query("""
            SELECT COALESCE(selected_provider,'UNASSIGNED') AS provider_name,
              COUNT(*) AS total,
              COUNT(*) FILTER (WHERE state='SENT') AS sent,
              COUNT(*) FILTER (WHERE state='UNKNOWN') AS unknown_count,
              COUNT(*) FILTER (WHERE state='RETRY_REQUIRED') AS retry_required,
              COUNT(*) FILTER (WHERE state='DEAD_LETTER_REQUIRED') AS dlq_required,
              COALESCE(SUM(attempt_count),0) AS attempts,
              ROUND(100.0*COUNT(*) FILTER (WHERE state='SENT')/
                NULLIF(COUNT(*) FILTER (WHERE state IN
                  ('SENT','UNKNOWN','RETRY_REQUIRED','DEAD_LETTER_REQUIRED')),0),2) AS sent_rate
            FROM sb_notification_delivery_workflows
            WHERE created_at >= NOW()-(? * INTERVAL '1 day')
            GROUP BY selected_provider ORDER BY total DESC,provider_name
            """,(rs,row) -> new ProviderReport(rs.getString("provider_name"),n(rs,"total"),
                n(rs,"sent"),n(rs,"unknown_count"),n(rs,"retry_required"),
                n(rs,"dlq_required"),n(rs,"attempts"),decimal(rs,"sent_rate")),days);
    }

    List<AttemptReport> attempts(int days) {
        return jdbc.query("""
            SELECT attempt_count,COUNT(*) AS workflow_count
            FROM sb_notification_delivery_workflows
            WHERE created_at >= NOW()-(? * INTERVAL '1 day')
            GROUP BY attempt_count ORDER BY attempt_count
            """,(rs,row) -> new AttemptReport(rs.getInt("attempt_count"),
                n(rs,"workflow_count")),days);
    }

    List<SlaReport> sla(int days) {
        return jdbc.query("""
            SELECT severity,status,COUNT(*) AS alert_count,
              COALESCE(AVG(observed_age_minutes),0) AS average_age_minutes,
              COALESCE(MAX(observed_age_minutes),0) AS maximum_age_minutes
            FROM sb_notification_sla_alerts
            WHERE created_at >= NOW()-(? * INTERVAL '1 day')
            GROUP BY severity,status
            ORDER BY CASE severity WHEN 'CRITICAL' THEN 1 WHEN 'HIGH' THEN 2
                                   WHEN 'MEDIUM' THEN 3 ELSE 4 END,status
            """,(rs,row) -> new SlaReport(rs.getString("severity"),rs.getString("status"),
                n(rs,"alert_count"),decimal(rs,"average_age_minutes"),
                n(rs,"maximum_age_minutes")),days);
    }

    private long n(Map<String,Object> row,String key) {
        Object value=row.get(key);
        return value==null?0:((Number)value).longValue();
    }

    private long n(java.sql.ResultSet rs,String key) throws java.sql.SQLException {
        return rs.getLong(key);
    }

    private BigDecimal decimal(Map<String,Object> row,String key) {
        Object value=row.get(key);
        return value==null?BigDecimal.ZERO:(BigDecimal)value;
    }

    private BigDecimal decimal(java.sql.ResultSet rs,String key) throws java.sql.SQLException {
        BigDecimal value=rs.getBigDecimal(key);
        return value==null?BigDecimal.ZERO:value;
    }
}

@Service
class NotificationAnalyticsService {
    private final NotificationAnalyticsRepository repository;

    NotificationAnalyticsService(NotificationAnalyticsRepository repository) {
        this.repository=repository;
    }

    OverviewReport overview(int days) { return repository.overview(days); }
    List<DailyReport> daily(int days) { return repository.daily(days); }
    List<ProviderReport> providers(int days) { return repository.providers(days); }
    List<AttemptReport> attempts(int days) { return repository.attempts(days); }
    List<SlaReport> sla(int days) { return repository.sla(days); }
}

@RestController
@RequestMapping("/api/notification-analytics")
@Validated
class NotificationAnalyticsController {
    private final NotificationAnalyticsService service;

    NotificationAnalyticsController(NotificationAnalyticsService service) {
        this.service=service;
    }

    @GetMapping("/overview")
    OverviewReport overview(@RequestParam(defaultValue="30") @Min(1) @Max(365) int days) {
        return service.overview(days);
    }

    @GetMapping("/daily")
    List<DailyReport> daily(@RequestParam(defaultValue="30") @Min(1) @Max(365) int days) {
        return service.daily(days);
    }

    @GetMapping("/providers")
    List<ProviderReport> providers(@RequestParam(defaultValue="30") @Min(1) @Max(365) int days) {
        return service.providers(days);
    }

    @GetMapping("/attempts")
    List<AttemptReport> attempts(@RequestParam(defaultValue="30") @Min(1) @Max(365) int days) {
        return service.attempts(days);
    }

    @GetMapping("/sla")
    List<SlaReport> sla(@RequestParam(defaultValue="30") @Min(1) @Max(365) int days) {
        return service.sla(days);
    }
}

record OverviewReport(int windowDays,long total,long sent,long unknown,long retryRequired,
    long deadLetterRequired,long claimed,long ready,long routingRequired,long cancelled,
    long totalAttempts,long workflowsWithMultipleAttempts,BigDecimal sentRatePercent,
    Instant generatedAt) {}

record DailyReport(String date,long total,long sent,long unknown,long retryRequired,
    long deadLetterRequired) {}

record ProviderReport(String providerName,long total,long sent,long unknown,long retryRequired,
    long deadLetterRequired,long attempts,BigDecimal sentRatePercent) {}

record AttemptReport(int attemptCount,long workflowCount) {}

record SlaReport(String severity,String status,long alertCount,
    BigDecimal averageAgeMinutes,long maximumAgeMinutes) {}
