/*
 * Program 251: Notification Provider Performance Monitoring System
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * Records provider observations and exposes rolling-window reliability metrics.
 * This is telemetry ingestion/reporting, not an SMTP sender or active failover
 * controller. Programs 245 and 250 can publish provider observations here.
 *
 * Event meanings:
 *   SUCCESS        provider accepted the request (not proof of inbox delivery)
 *   FAILURE        definite provider-side failure
 *   TIMEOUT        provider response timed out; delivery may be ambiguous
 *   HEALTH_CHECK   reachability probe result; does not prove send capability
 *
 * Configure APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD_BCRYPT.
 * Example:
 *   POST /api/notification-providers/observations
 *   GET  /api/notification-providers/metrics?minutes=60
 *
 * Production: use migrations, TLS, role-based access, retention policies,
 * restricted telemetry ingestion, and a read-only role for metrics queries.
 */
package demo.notifications.providers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import jakarta.annotation.PostConstruct;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
public class JDBCFunctionSpringBootNotificationProviderPerformanceMonitoringSystemDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationProviderPerformanceMonitoringSystemDemo.class, args);
    }
}

@Configuration
class ProviderMonitoringSecurityConfiguration {
    @Bean
    PasswordEncoder providerMonitoringPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService providerMonitoringUsers(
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
    SecurityFilterChain providerMonitoringSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
            .httpBasic(Customizer.withDefaults())
            .build();
    }
}

@Repository
class ProviderObservationRepository {
    private final JdbcTemplate jdbc;

    ProviderObservationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void initializeSchema() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_provider_observations (
              id BIGSERIAL PRIMARY KEY,
              observation_key VARCHAR(160) NOT NULL UNIQUE,
              provider_name VARCHAR(80) NOT NULL,
              event_type VARCHAR(24) NOT NULL CHECK
                (event_type IN ('SUCCESS','FAILURE','TIMEOUT','HEALTH_CHECK')),
              latency_ms BIGINT,
              failover_used BOOLEAN NOT NULL DEFAULT FALSE,
              correlation_id VARCHAR(160),
              safe_detail VARCHAR(500),
              occurred_at TIMESTAMPTZ NOT NULL,
              created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
              CHECK (latency_ms IS NULL OR latency_ms >= 0)
            )
            """);
        jdbc.execute("""
            CREATE INDEX IF NOT EXISTS ix_sb_provider_observations_provider_time
            ON sb_notification_provider_observations(provider_name, occurred_at DESC)
            """);
        jdbc.execute("""
            CREATE INDEX IF NOT EXISTS ix_sb_provider_observations_event_time
            ON sb_notification_provider_observations(event_type, occurred_at DESC)
            """);
    }

    @Transactional
    void insert(ProviderObservationRequest request) {
        int inserted = jdbc.update("""
            INSERT INTO sb_notification_provider_observations
              (observation_key, provider_name, event_type, latency_ms, failover_used,
               correlation_id, safe_detail, occurred_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (observation_key) DO NOTHING
            """, request.observationKey(), request.providerName(), request.eventType(),
            request.latencyMs(), request.failoverUsed(), request.correlationId(),
            sanitize(request.safeDetail()), request.occurredAt());
        if (inserted == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "An observation with this idempotency key already exists.");
        }
    }

    List<ProviderMetric> metrics(int minutes) {
        return jdbc.query("""
            SELECT provider_name,
              COUNT(*) FILTER (WHERE event_type IN ('SUCCESS','FAILURE','TIMEOUT')) AS send_attempts,
              COUNT(*) FILTER (WHERE event_type='SUCCESS') AS successes,
              COUNT(*) FILTER (WHERE event_type='FAILURE') AS failures,
              COUNT(*) FILTER (WHERE event_type='TIMEOUT') AS timeouts,
              COUNT(*) FILTER (WHERE event_type='HEALTH_CHECK') AS health_checks,
              COUNT(*) FILTER (WHERE event_type='HEALTH_CHECK'
                                AND safe_detail='HEALTHY') AS healthy_probes,
              COUNT(*) FILTER (WHERE failover_used) AS failover_observations,
              COALESCE(AVG(latency_ms) FILTER
                (WHERE event_type IN ('SUCCESS','FAILURE','TIMEOUT') AND latency_ms IS NOT NULL),0)
                AS avg_latency_ms,
              COALESCE(percentile_cont(0.50) WITHIN GROUP (ORDER BY latency_ms)
                FILTER (WHERE event_type IN ('SUCCESS','FAILURE','TIMEOUT') AND latency_ms IS NOT NULL),0)
                AS p50_latency_ms,
              COALESCE(percentile_cont(0.95) WITHIN GROUP (ORDER BY latency_ms)
                FILTER (WHERE event_type IN ('SUCCESS','FAILURE','TIMEOUT') AND latency_ms IS NOT NULL),0)
                AS p95_latency_ms,
              MAX(occurred_at) AS last_observed_at
            FROM sb_notification_provider_observations
            WHERE occurred_at >= NOW() - (? * INTERVAL '1 minute')
            GROUP BY provider_name
            ORDER BY provider_name
            """, (rs, row) -> {
                long attempts = rs.getLong("send_attempts");
                long successes = rs.getLong("successes");
                long failures = rs.getLong("failures");
                long timeouts = rs.getLong("timeouts");
                long classified = successes + failures + timeouts;
                BigDecimal successRate = classified == 0 ? BigDecimal.ZERO :
                    BigDecimal.valueOf(successes * 100.0 / classified).setScale(2, RoundingMode.HALF_UP);
                return new ProviderMetric(
                    rs.getString("provider_name"), attempts, successes, failures, timeouts,
                    rs.getLong("health_checks"), rs.getLong("healthy_probes"),
                    rs.getLong("failover_observations"), successRate,
                    decimal(rs.getObject("avg_latency_ms")),
                    decimal(rs.getObject("p50_latency_ms")),
                    decimal(rs.getObject("p95_latency_ms")),
                    rs.getTimestamp("last_observed_at").toInstant());
            }, minutes);
    }

    List<ProviderTimelinePoint> timeline(String provider, int hours) {
        return jdbc.query("""
            SELECT date_trunc('hour', occurred_at) AS bucket,
              COUNT(*) FILTER (WHERE event_type='SUCCESS') AS successes,
              COUNT(*) FILTER (WHERE event_type='FAILURE') AS failures,
              COUNT(*) FILTER (WHERE event_type='TIMEOUT') AS timeouts,
              COUNT(*) FILTER (WHERE event_type='HEALTH_CHECK') AS health_checks
            FROM sb_notification_provider_observations
            WHERE provider_name=? AND occurred_at >= NOW() - (? * INTERVAL '1 hour')
            GROUP BY date_trunc('hour', occurred_at)
            ORDER BY bucket
            """, (rs, row) -> new ProviderTimelinePoint(
                rs.getTimestamp("bucket").toInstant(), rs.getLong("successes"),
                rs.getLong("failures"), rs.getLong("timeouts"), rs.getLong("health_checks")),
            provider, hours);
    }

    List<RecentProviderEvent> recent(String provider, int limit) {
        return jdbc.query("""
            SELECT observation_key, provider_name, event_type, latency_ms,
                   failover_used, correlation_id, safe_detail, occurred_at
            FROM sb_notification_provider_observations
            WHERE (? IS NULL OR provider_name=?)
            ORDER BY occurred_at DESC, id DESC LIMIT ?
            """, (rs, row) -> new RecentProviderEvent(
                rs.getString("observation_key"), rs.getString("provider_name"),
                rs.getString("event_type"), (Long) rs.getObject("latency_ms"),
                rs.getBoolean("failover_used"), rs.getString("correlation_id"),
                rs.getString("safe_detail"), rs.getTimestamp("occurred_at").toInstant()),
            provider, provider, limit);
    }

    private BigDecimal decimal(Object value) {
        return new BigDecimal(value.toString()).setScale(2, RoundingMode.HALF_UP);
    }

    private String sanitize(String detail) {
        if (detail == null || detail.isBlank()) return null;
        String safe = detail.replaceAll("[\\r\\n\\t]", " ")
            .replaceAll("(?i)(password|token|secret|authorization)=\\S+", "$1=[REDACTED]");
        return safe.substring(0, Math.min(safe.length(), 500));
    }
}

@Service
class ProviderPerformanceMonitoringService {
    private final ProviderObservationRepository repository;

    ProviderPerformanceMonitoringService(ProviderObservationRepository repository) {
        this.repository = repository;
    }

    @PostConstruct
    void initialize() {
        repository.initializeSchema();
    }

    void record(ProviderObservationRequest request) {
        repository.insert(request);
    }

    List<ProviderMetric> metrics(int minutes) {
        return repository.metrics(minutes);
    }

    List<ProviderTimelinePoint> timeline(String provider, int hours) {
        return repository.timeline(provider, hours);
    }

    List<RecentProviderEvent> recent(String provider, int limit) {
        return repository.recent(provider, limit);
    }
}

@RestController
@RequestMapping("/api/notification-providers")
class ProviderPerformanceMonitoringController {
    private final ProviderPerformanceMonitoringService service;

    ProviderPerformanceMonitoringController(ProviderPerformanceMonitoringService service) {
        this.service = service;
    }

    @PostMapping("/observations")
    @ResponseStatus(HttpStatus.CREATED)
    MapResponse record(@Valid @RequestBody ProviderObservationRequest request) {
        service.record(request);
        return new MapResponse("recorded", "Provider observation stored.");
    }

    @GetMapping("/metrics")
    List<ProviderMetric> metrics(
            @RequestParam(defaultValue = "60") @Min(1) @Max(10080) int minutes) {
        return service.metrics(minutes);
    }

    @GetMapping("/{providerName}/timeline")
    List<ProviderTimelinePoint> timeline(
            @PathVariable @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String providerName,
            @RequestParam(defaultValue = "24") @Min(1) @Max(720) int hours) {
        return service.timeline(providerName, hours);
    }

    @GetMapping("/observations/recent")
    List<RecentProviderEvent> recent(
            @RequestParam(required = false)
                @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String provider,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return service.recent(provider, limit);
    }
}

record ProviderObservationRequest(
    @NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,160}") String observationKey,
    @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String providerName,
    @NotBlank @Pattern(regexp = "SUCCESS|FAILURE|TIMEOUT|HEALTH_CHECK") String eventType,
    @Min(0) @Max(600000) Long latencyMs,
    boolean failoverUsed,
    @Pattern(regexp = "[A-Za-z0-9._:-]{0,160}") String correlationId,
    @Size(max = 500) String safeDetail,
    @NotNull Instant occurredAt) {}

record ProviderMetric(String providerName, long sendAttempts, long successes,
                      long failures, long timeouts, long healthChecks, long healthyProbes,
                      long failoverObservations, BigDecimal successRatePercent,
                      BigDecimal averageLatencyMs, BigDecimal p50LatencyMs,
                      BigDecimal p95LatencyMs, Instant lastObservedAt) {}

record ProviderTimelinePoint(Instant hour, long successes, long failures,
                             long timeouts, long healthChecks) {}

record RecentProviderEvent(String observationKey, String providerName, String eventType,
                           Long latencyMs, boolean failoverUsed, String correlationId,
                           String safeDetail, Instant occurredAt) {}

record MapResponse(String status, String message) {}
