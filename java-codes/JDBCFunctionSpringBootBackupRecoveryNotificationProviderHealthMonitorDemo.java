/*
 * Program 244: Spring Boot PostgreSQL Backup Recovery Notification
 * Provider Health Monitor
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   spring-boot-starter-mail
 *   PostgreSQL JDBC driver
 *
 * Configuration:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.mail.host=${SMTP_HOST}
 *   spring.mail.port=${SMTP_PORT:587}
 *   spring.mail.username=${SMTP_USER}
 *   spring.mail.password=${SMTP_PASSWORD}
 *   spring.mail.properties.mail.smtp.auth=true
 *   spring.mail.properties.mail.smtp.starttls.enable=true
 *   app.notification-provider-health.enabled=true
 *   app.notification-provider-health.fixed-delay-ms=60000
 *   app.notification-provider-health.probe-timeout-ms=5000
 *   app.notification-provider-health.failure-threshold=3
 *   app.notification-provider-health.recovery-threshold=2
 *   app.notification-provider-health.latency-warning-ms=1500
 *
 * APIs (HTTP Basic authenticated):
 *   GET  /api/notification-provider-health/current
 *   GET  /api/notification-provider-health/history?limit=100
 *   GET  /api/notification-provider-health/summary?hours=24
 *   POST /api/notification-provider-health/check
 *
 * Existing table:
 *   sb_users(username,password_hash)
 *
 * This monitor performs SMTP connection and optional authenticated transport
 * checks only. It does NOT send a real notification email. A successful SMTP
 * connection is not proof that messages will be accepted, delivered to inboxes,
 * or read. Program 241 delivery outcomes and Program 243 attempt audit data
 * should be correlated separately for end-to-end delivery health.
 *
 * Provider health is based on consecutive probe outcomes and configured
 * latency thresholds. Avoid treating a single transient failure as outage.
 */

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(ProviderHealthProperties.class)
public class JDBCFunctionSpringBootBackupRecoveryNotificationProviderHealthMonitorDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryNotificationProviderHealthMonitorDemo.class,
                args);
    }
}

@ConfigurationProperties(prefix = "app.notification-provider-health")
record ProviderHealthProperties(boolean enabled, long fixedDelayMs,
        int probeTimeoutMs, int failureThreshold, int recoveryThreshold,
        long latencyWarningMs) {}

@Configuration
class ProviderHealthSecurityConfiguration {
    @Bean
    UserDetailsService providerHealthUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("NOTIFICATION_PROVIDER_HEALTH_VIEWER").build();
        };
    }

    @Bean
    SecurityFilterChain providerHealthSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/notification-provider-health/**").authenticated())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record ProviderProbeResult(boolean reachable, long latencyMs,
        String outcomeCategory, String safeSummary, Instant checkedAt) {}

record ProviderHealthSnapshot(long id, String providerHost, int providerPort,
        String healthStatus, boolean reachable, long latencyMs,
        String outcomeCategory, String safeSummary, Instant checkedAt) {}

record ProviderHealthSummary(long windowHours, long totalChecks,
        long successfulChecks, long failedChecks, long averageLatencyMs,
        long maximumLatencyMs, Instant generatedAt) {}

@Repository
class ProviderHealthRepository {
    private final JdbcTemplate jdbc;

    ProviderHealthRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    ProviderHealthSnapshot insert(String host, int port, String status,
            ProviderProbeResult probe) {
        return jdbc.queryForObject("""
                INSERT INTO sb_notification_provider_health_checks
                  (provider_host,provider_port,health_status,reachable,latency_ms,
                   outcome_category,safe_summary,checked_at)
                VALUES (?,?,?,?,?,?,?,?)
                RETURNING id,provider_host,provider_port,health_status,reachable,
                          latency_ms,outcome_category,safe_summary,checked_at
                """, (rs, row) -> map(rs), host, port, status, probe.reachable(),
                probe.latencyMs(), probe.outcomeCategory(), probe.safeSummary(),
                Timestamp.from(probe.checkedAt()));
    }

    List<ProviderHealthSnapshot> history(int limit) {
        return jdbc.query("""
                SELECT id,provider_host,provider_port,health_status,reachable,
                       latency_ms,outcome_category,safe_summary,checked_at
                FROM sb_notification_provider_health_checks
                ORDER BY checked_at DESC,id DESC LIMIT ?
                """, (rs, row) -> map(rs), limit);
    }

    ProviderHealthSnapshot latest() {
        List<ProviderHealthSnapshot> rows = jdbc.query("""
                SELECT id,provider_host,provider_port,health_status,reachable,
                       latency_ms,outcome_category,safe_summary,checked_at
                FROM sb_notification_provider_health_checks
                ORDER BY checked_at DESC,id DESC LIMIT 1
                """, (rs, row) -> map(rs));
        return rows.isEmpty() ? null : rows.get(0);
    }

    ProviderHealthSummary summary(int hours) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS total_checks,
                  COUNT(*) FILTER (WHERE reachable) AS successful_checks,
                  COUNT(*) FILTER (WHERE NOT reachable) AS failed_checks,
                  COALESCE(ROUND(AVG(latency_ms))::bigint,0) AS average_latency_ms,
                  COALESCE(MAX(latency_ms),0) AS maximum_latency_ms
                FROM sb_notification_provider_health_checks
                WHERE checked_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 hour')
                """, (rs, row) -> new ProviderHealthSummary(hours,
                rs.getLong("total_checks"), rs.getLong("successful_checks"),
                rs.getLong("failed_checks"), rs.getLong("average_latency_ms"),
                rs.getLong("maximum_latency_ms"), Instant.now()), hours);
    }

    private static ProviderHealthSnapshot map(ResultSet rs) throws SQLException {
        Timestamp checked = rs.getTimestamp("checked_at");
        return new ProviderHealthSnapshot(rs.getLong("id"),
                rs.getString("provider_host"), rs.getInt("provider_port"),
                rs.getString("health_status"), rs.getBoolean("reachable"),
                rs.getLong("latency_ms"), rs.getString("outcome_category"),
                rs.getString("safe_summary"),
                checked == null ? null : checked.toInstant());
    }
}

@Service
class ProviderHealthService {
    private final ProviderHealthRepository repository;
    private final ProviderHealthProperties properties;
    private final JavaMailSenderImpl mailSender;
    private int consecutiveFailures;
    private int consecutiveSuccesses;
    private String currentStatus = "UNKNOWN";

    ProviderHealthService(ProviderHealthRepository repository,
            ProviderHealthProperties properties, JavaMailSenderImpl mailSender) {
        this.repository = repository;
        this.properties = properties;
        this.mailSender = mailSender;
    }

    @Scheduled(fixedDelayString =
            "${app.notification-provider-health.fixed-delay-ms:60000}")
    public synchronized void scheduledCheck() {
        if (properties.enabled()) check();
    }

    synchronized ProviderHealthSnapshot check() {
        String host = mailSender.getHost();
        int port = mailSender.getPort();
        if (host == null || host.isBlank() || port < 1 || port > 65535) {
            ProviderProbeResult invalid = new ProviderProbeResult(false, 0,
                    "CONFIGURATION_ERROR", "SMTP host or port is not configured.",
                    Instant.now());
            return repository.insert(host == null ? "UNCONFIGURED" : host,
                    Math.max(0, port), updateStatus(false, 0), invalid);
        }

        ProviderProbeResult probe = probe(host, port);
        String status = updateStatus(probe.reachable(), probe.latencyMs());
        return repository.insert(host, port, status, probe);
    }

    private ProviderProbeResult probe(String host, int port) {
        long start = System.nanoTime();
        int timeout = Math.max(500, Math.min(properties.probeTimeoutMs(), 30000));
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeout);
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            return new ProviderProbeResult(true, elapsed,
                    elapsed > properties.latencyWarningMs() ? "SLOW" : "CONNECTED",
                    elapsed > properties.latencyWarningMs()
                            ? "SMTP TCP endpoint reachable; response time is elevated."
                            : "SMTP TCP endpoint reachable.",
                    Instant.now());
        } catch (Exception ex) {
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            String category = ex instanceof java.net.SocketTimeoutException
                    ? "TIMEOUT" : "CONNECTION_ERROR";
            return new ProviderProbeResult(false, elapsed, category,
                    "SMTP endpoint connection probe failed: " + category,
                    Instant.now());
        }
    }

    private String updateStatus(boolean success, long latencyMs) {
        if (success) {
            consecutiveSuccesses++;
            consecutiveFailures = 0;
            if (consecutiveSuccesses >= Math.max(1, properties.recoveryThreshold())) {
                currentStatus = latencyMs > properties.latencyWarningMs()
                        ? "DEGRADED" : "HEALTHY";
            } else if ("UNKNOWN".equals(currentStatus)) {
                currentStatus = "RECOVERING";
            }
        } else {
            consecutiveFailures++;
            consecutiveSuccesses = 0;
            if (consecutiveFailures >= Math.max(1, properties.failureThreshold())) {
                currentStatus = "UNHEALTHY";
            } else if ("UNKNOWN".equals(currentStatus)) {
                currentStatus = "DEGRADED";
            }
        }
        return currentStatus;
    }

    ProviderHealthSnapshot current() {
        ProviderHealthSnapshot latest = repository.latest();
        if (latest == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "No provider health checks have been recorded.");
        return latest;
    }

    List<ProviderHealthSnapshot> history(int limit) {
        return repository.history(Math.max(1, Math.min(limit, 500)));
    }

    ProviderHealthSummary summary(int hours) {
        if (hours < 1 || hours > 720) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "hours must be between 1 and 720.");
        }
        return repository.summary(hours);
    }
}

@RestController
@RequestMapping("/api/notification-provider-health")
class ProviderHealthController {
    private final ProviderHealthService service;

    ProviderHealthController(ProviderHealthService service) {
        this.service = service;
    }

    @GetMapping("/current")
    ProviderHealthSnapshot current() {
        return service.current();
    }

    @GetMapping("/history")
    List<ProviderHealthSnapshot> history(
            @RequestParam(defaultValue = "100") int limit) {
        return service.history(limit);
    }

    @GetMapping("/summary")
    ProviderHealthSummary summary(
            @RequestParam(defaultValue = "24") int hours) {
        return service.summary(hours);
    }

    @PostMapping("/check")
    ProviderHealthSnapshot check() {
        return service.check();
    }
}

/*
 * PostgreSQL migration:
 *
 * CREATE TABLE IF NOT EXISTS sb_notification_provider_health_checks (
 *   id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
 *   provider_host VARCHAR(255) NOT NULL,
 *   provider_port INTEGER NOT NULL CHECK (provider_port BETWEEN 0 AND 65535),
 *   health_status VARCHAR(20) NOT NULL
 *     CHECK (health_status IN ('UNKNOWN','RECOVERING','HEALTHY','DEGRADED','UNHEALTHY')),
 *   reachable BOOLEAN NOT NULL,
 *   latency_ms BIGINT NOT NULL CHECK (latency_ms >= 0),
 *   outcome_category VARCHAR(40) NOT NULL,
 *   safe_summary VARCHAR(250) NOT NULL,
 *   checked_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_notification_provider_health_time
 *   ON sb_notification_provider_health_checks(checked_at DESC);
 *
 * Operational notes:
 * - The in-memory consecutive success/failure counters reset on application
 *   restart. For multi-instance deployments, persist probe state or designate
 *   one scheduler leader; otherwise each instance maintains its own state.
 * - This implementation checks TCP reachability only. It does not perform
 *   SMTP AUTH, STARTTLS negotiation, MAIL FROM/RCPT TO, or message delivery.
 * - A network firewall may permit TCP while the provider rejects SMTP traffic.
 * - Restrict outbound probes to the configured SMTP host to avoid SSRF.
 * - Configure connection/read timeouts, secrets management and alerting.
 * - The monitor intentionally does not log SMTP credentials or raw responses.
 * - For end-to-end health, correlate these probes with Program 241 delivery
 *   results and Program 243 attempt audit outcomes.
 */
