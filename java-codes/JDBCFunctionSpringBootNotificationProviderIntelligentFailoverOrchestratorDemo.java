/*
 * Program 253: Notification Provider Intelligent Failover Orchestrator
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * This service makes a provider ROUTING DECISION. It does not send mail and
 * does not perform automatic post-send failover. The caller must use the
 * returned provider and route token, then report the result to its dispatch
 * workflow. Never switch providers after a timeout/ambiguous send unless the
 * idempotency/reconciliation layer proves that the first provider did not
 * accept the message.
 *
 * Reads telemetry from Program 251:
 *   sb_notification_provider_observations
 * Reads breaker state from Program 252:
 *   sb_notification_provider_circuits
 *
 * Creates:
 *   sb_notification_provider_route_policy
 *   sb_notification_provider_route_decisions
 *
 * Configure APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD_BCRYPT.
 * POST /api/provider-routing/decisions
 * GET  /api/provider-routing/policies
 * PUT  /api/provider-routing/policies
 *
 * Production: use schema migrations, TLS, role-based permissions, and a
 * durable dispatch/idempotency coordinator. Route decisions are sticky by
 * idempotency key; a repeated request returns the original decision.
 */
package demo.notifications.routing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.annotation.PostConstruct;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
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
public class JDBCFunctionSpringBootNotificationProviderIntelligentFailoverOrchestratorDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationProviderIntelligentFailoverOrchestratorDemo.class, args);
    }
}

@Configuration
class ProviderRoutingSecurityConfiguration {
    @Bean
    PasswordEncoder routingPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService routingUsers(
            PasswordEncoder encoder,
            @Value("${APP_ADMIN_USERNAME:operator}") String username,
            @Value("${APP_ADMIN_PASSWORD_BCRYPT:}") String passwordHash) {
        if (passwordHash == null || !passwordHash.startsWith("$2")) {
            throw new IllegalStateException("Set APP_ADMIN_PASSWORD_BCRYPT to a BCrypt hash.");
        }
        return new InMemoryUserDetailsManager(
            User.withUsername(username).password(passwordHash).roles("OPERATOR", "DISPATCHER").build());
    }

    @Bean
    SecurityFilterChain routingSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
            .httpBasic(Customizer.withDefaults())
            .build();
    }
}

@Repository
class ProviderRoutingRepository {
    private final JdbcTemplate jdbc;

    ProviderRoutingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_provider_route_policy (
              provider_name VARCHAR(80) PRIMARY KEY,
              enabled BOOLEAN NOT NULL DEFAULT TRUE,
              priority INTEGER NOT NULL DEFAULT 100,
              weight INTEGER NOT NULL DEFAULT 1,
              minimum_success_rate NUMERIC(5,2) NOT NULL DEFAULT 90.00,
              max_observation_age_minutes INTEGER NOT NULL DEFAULT 60,
              updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
              CHECK (weight > 0),
              CHECK (minimum_success_rate BETWEEN 0 AND 100),
              CHECK (max_observation_age_minutes BETWEEN 1 AND 10080)
            )
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_provider_route_decisions (
              id BIGSERIAL PRIMARY KEY,
              idempotency_key VARCHAR(160) NOT NULL UNIQUE,
              route_token UUID NOT NULL UNIQUE,
              selected_provider VARCHAR(80),
              decision_status VARCHAR(24) NOT NULL CHECK
                (decision_status IN ('SELECTED','NO_PROVIDER')),
              decision_reason VARCHAR(500) NOT NULL,
              created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
            )
            """);
    }

    @Transactional
    RouteDecision decide(RouteRequest request) {
        List<RouteDecision> existing = jdbc.query("""
            SELECT idempotency_key,route_token,selected_provider,decision_status,
                   decision_reason,created_at
            FROM sb_notification_provider_route_decisions
            WHERE idempotency_key=?
            """, (rs, row) -> new RouteDecision(
                rs.getString("idempotency_key"), rs.getObject("route_token", UUID.class),
                rs.getString("selected_provider"), rs.getString("decision_status"),
                rs.getString("decision_reason"), rs.getTimestamp("created_at").toInstant()),
            request.idempotencyKey());
        if (!existing.isEmpty()) return existing.get(0);

        List<Candidate> candidates = jdbc.query("""
            SELECT p.provider_name,p.priority,p.weight,p.minimum_success_rate,
                   COALESCE(m.send_attempts,0) AS send_attempts,
                   COALESCE(m.successes,0) AS successes,
                   COALESCE(m.failures,0) AS failures,
                   COALESCE(m.timeouts,0) AS timeouts,
                   COALESCE(m.success_rate,100.00) AS success_rate,
                   COALESCE(m.avg_latency_ms,0) AS avg_latency_ms,
                   c.state AS circuit_state,
                   c.open_until,
                   m.latest_observation
            FROM sb_notification_provider_route_policy p
            LEFT JOIN sb_notification_provider_circuits c
              ON c.provider_name=p.provider_name
            LEFT JOIN LATERAL (
              SELECT
                COUNT(*) FILTER (WHERE event_type IN ('SUCCESS','FAILURE','TIMEOUT')) AS send_attempts,
                COUNT(*) FILTER (WHERE event_type='SUCCESS') AS successes,
                COUNT(*) FILTER (WHERE event_type='FAILURE') AS failures,
                COUNT(*) FILTER (WHERE event_type='TIMEOUT') AS timeouts,
                CASE WHEN COUNT(*) FILTER (WHERE event_type IN ('SUCCESS','FAILURE','TIMEOUT'))=0
                     THEN 100.00
                     ELSE 100.0 * COUNT(*) FILTER (WHERE event_type='SUCCESS') /
                       COUNT(*) FILTER (WHERE event_type IN ('SUCCESS','FAILURE','TIMEOUT')) END AS success_rate,
                COALESCE(AVG(latency_ms) FILTER
                  (WHERE event_type IN ('SUCCESS','FAILURE','TIMEOUT') AND latency_ms IS NOT NULL),0)
                  AS avg_latency_ms,
                MAX(occurred_at) AS latest_observation
              FROM sb_notification_provider_observations o
              WHERE o.provider_name=p.provider_name
                AND o.occurred_at >= NOW() - (p.max_observation_age_minutes * INTERVAL '1 minute')
            ) m ON TRUE
            WHERE p.enabled=TRUE
              AND (c.state IS NULL OR c.state='CLOSED')
              AND COALESCE(m.success_rate,100.00) >= p.minimum_success_rate
            ORDER BY p.priority ASC,
                     (COALESCE(m.avg_latency_ms,0) / p.weight) ASC,
                     p.provider_name ASC
            FOR UPDATE OF p
            """, (rs, row) -> new Candidate(
                rs.getString("provider_name"), rs.getInt("priority"), rs.getInt("weight"),
                rs.getBigDecimal("minimum_success_rate"), rs.getLong("send_attempts"),
                rs.getLong("successes"), rs.getLong("failures"), rs.getLong("timeouts"),
                rs.getBigDecimal("success_rate"), rs.getBigDecimal("avg_latency_ms"),
                rs.getString("circuit_state"),
                rs.getTimestamp("open_until") == null ? null : rs.getTimestamp("open_until").toInstant(),
                rs.getTimestamp("latest_observation") == null ? null :
                    rs.getTimestamp("latest_observation").toInstant()));

        UUID token = UUID.randomUUID();
        Candidate selected = candidates.isEmpty() ? null : candidates.get(0);
        String status = selected == null ? "NO_PROVIDER" : "SELECTED";
        String provider = selected == null ? null : selected.providerName();
        String reason = selected == null
            ? "No enabled provider satisfies the current circuit and reliability policy."
            : "Selected eligible provider using priority, observed latency, and configured weight.";

        jdbc.update("""
            INSERT INTO sb_notification_provider_route_decisions
              (idempotency_key,route_token,selected_provider,decision_status,decision_reason)
            VALUES (?,?,?,?,?)
            ON CONFLICT (idempotency_key) DO NOTHING
            """, request.idempotencyKey(), token, provider, status, reason);

        return jdbc.queryForObject("""
            SELECT idempotency_key,route_token,selected_provider,decision_status,
                   decision_reason,created_at
            FROM sb_notification_provider_route_decisions WHERE idempotency_key=?
            """, (rs, row) -> new RouteDecision(
                rs.getString("idempotency_key"), rs.getObject("route_token", UUID.class),
                rs.getString("selected_provider"), rs.getString("decision_status"),
                rs.getString("decision_reason"), rs.getTimestamp("created_at").toInstant()),
            request.idempotencyKey());
    }

    @Transactional
    void upsertPolicy(ProviderPolicyRequest request) {
        jdbc.update("""
            INSERT INTO sb_notification_provider_route_policy
              (provider_name,enabled,priority,weight,minimum_success_rate,max_observation_age_minutes)
            VALUES (?,?,?,?,?,?)
            ON CONFLICT (provider_name) DO UPDATE SET
              enabled=EXCLUDED.enabled,priority=EXCLUDED.priority,weight=EXCLUDED.weight,
              minimum_success_rate=EXCLUDED.minimum_success_rate,
              max_observation_age_minutes=EXCLUDED.max_observation_age_minutes,
              updated_at=NOW()
            """, request.providerName(), request.enabled(), request.priority(), request.weight(),
            request.minimumSuccessRate(), request.maxObservationAgeMinutes());
    }

    List<ProviderPolicyView> policies() {
        return jdbc.query("""
            SELECT provider_name,enabled,priority,weight,minimum_success_rate,
                   max_observation_age_minutes,updated_at
            FROM sb_notification_provider_route_policy ORDER BY priority,provider_name
            """, (rs, row) -> new ProviderPolicyView(
                rs.getString("provider_name"),rs.getBoolean("enabled"),rs.getInt("priority"),
                rs.getInt("weight"),rs.getBigDecimal("minimum_success_rate"),
                rs.getInt("max_observation_age_minutes"),rs.getTimestamp("updated_at").toInstant()));
    }

    List<RouteHistory> recent(int limit) {
        return jdbc.query("""
            SELECT idempotency_key,route_token,selected_provider,decision_status,
                   decision_reason,created_at
            FROM sb_notification_provider_route_decisions
            ORDER BY created_at DESC,id DESC LIMIT ?
            """, (rs, row) -> new RouteHistory(
                rs.getString("idempotency_key"),rs.getObject("route_token",UUID.class),
                rs.getString("selected_provider"),rs.getString("decision_status"),
                rs.getString("decision_reason"),rs.getTimestamp("created_at").toInstant()),limit);
    }

    private record Candidate(String providerName,int priority,int weight,
        BigDecimal minimumSuccessRate,long sendAttempts,long successes,long failures,long timeouts,
        BigDecimal successRate,BigDecimal averageLatencyMs,String circuitState,
        Instant openUntil,Instant latestObservation) {}
}

@Service
class ProviderIntelligentRoutingService {
    private final ProviderRoutingRepository repository;

    ProviderIntelligentRoutingService(ProviderRoutingRepository repository) {
        this.repository = repository;
    }

    @PostConstruct
    void initialize() {
        repository.initialize();
    }

    RouteDecision decide(RouteRequest request) {
        return repository.decide(request);
    }

    void updatePolicy(ProviderPolicyRequest request) {
        repository.upsertPolicy(request);
    }

    List<ProviderPolicyView> policies() {
        return repository.policies();
    }

    List<RouteHistory> recent(int limit) {
        return repository.recent(limit);
    }
}

@RestController
@RequestMapping("/api/provider-routing")
class ProviderIntelligentRoutingController {
    private final ProviderIntelligentRoutingService service;

    ProviderIntelligentRoutingController(ProviderIntelligentRoutingService service) {
        this.service = service;
    }

    @PostMapping("/decisions")
    RouteDecision decide(@Valid @RequestBody RouteRequest request) {
        return service.decide(request);
    }

    @PutMapping("/policies")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updatePolicy(@Valid @RequestBody ProviderPolicyRequest request) {
        service.updatePolicy(request);
    }

    @GetMapping("/policies")
    List<ProviderPolicyView> policies() {
        return service.policies();
    }

    @GetMapping("/decisions/recent")
    List<RouteHistory> recent(@RequestParam(defaultValue="50") @Min(1) @Max(200) int limit) {
        return service.recent(limit);
    }
}

record RouteRequest(
    @NotBlank @Pattern(regexp="[A-Za-z0-9._:-]{1,160}") String idempotencyKey) {}

record ProviderPolicyRequest(
    @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,80}") String providerName,
    boolean enabled,
    @Min(1) @Max(10000) int priority,
    @Min(1) @Max(100) int weight,
    @Min(0) @Max(100) BigDecimal minimumSuccessRate,
    @Min(1) @Max(10080) int maxObservationAgeMinutes) {}

record RouteDecision(String idempotencyKey, UUID routeToken, String selectedProvider,
                     String decisionStatus, String decisionReason, Instant createdAt) {}

record ProviderPolicyView(String providerName, boolean enabled, int priority, int weight,
                          BigDecimal minimumSuccessRate, int maxObservationAgeMinutes,
                          Instant updatedAt) {}

record RouteHistory(String idempotencyKey, UUID routeToken, String selectedProvider,
                    String decisionStatus, String decisionReason, Instant createdAt) {}
