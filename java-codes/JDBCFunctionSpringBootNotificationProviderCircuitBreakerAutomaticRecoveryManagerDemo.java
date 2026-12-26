/*
 * Program 252: Notification Provider Circuit Breaker & Automatic Recovery
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * Controls whether a worker may attempt a provider operation. It does NOT send
 * email. A caller must acquire a permit before sending and report the outcome
 * using the returned permit token.
 *
 * States:
 *   CLOSED     normal traffic; consecutive failures can open the circuit.
 *   OPEN       traffic blocked until open_until.
 *   HALF_OPEN  limited probe permits; success closes, failure reopens.
 *
 * A permit timeout is treated as an UNKNOWN outcome, not as a provider failure.
 * A caller must not retry a notification merely because its circuit permit
 * expired. Reconcile delivery using Program 246's idempotency workflow.
 *
 * Configure APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD_BCRYPT.
 * Example:
 *   POST /api/provider-circuits/{provider}/permits
 *   POST /api/provider-circuits/{provider}/permits/{token}/outcome
 *   GET  /api/provider-circuits
 *
 * Production: use migrations, TLS, per-role authorization, durable monitoring,
 * and coordinate breaker permits with the provider adapter and idempotency layer.
 */
package demo.notifications.circuitbreaker;

import java.time.Instant;
import java.util.List;
import java.util.Map;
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
public class JDBCFunctionSpringBootNotificationProviderCircuitBreakerAutomaticRecoveryManagerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationProviderCircuitBreakerAutomaticRecoveryManagerDemo.class, args);
    }
}

@Configuration
class CircuitBreakerSecurityConfiguration {
    @Bean
    PasswordEncoder circuitPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService circuitUsers(
            PasswordEncoder encoder,
            @Value("\u0024{APP_ADMIN_USERNAME:operator}") String username,
            @Value("\u0024{APP_ADMIN_PASSWORD_BCRYPT:}") String passwordHash) {
        if (passwordHash == null || !passwordHash.startsWith("\u0024" + "2")) {
            throw new IllegalStateException("Set APP_ADMIN_PASSWORD_BCRYPT to a BCrypt hash.");
        }
        return new InMemoryUserDetailsManager(
            User.withUsername(username).password(passwordHash).roles("OPERATOR", "WORKER").build());
    }

    @Bean
    SecurityFilterChain circuitSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
            .httpBasic(Customizer.withDefaults())
            .build();
    }
}

@Repository
class ProviderCircuitRepository {
    private final JdbcTemplate jdbc;

    ProviderCircuitRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_provider_circuits (
              provider_name VARCHAR(80) PRIMARY KEY,
              state VARCHAR(16) NOT NULL CHECK (state IN ('CLOSED','OPEN','HALF_OPEN')),
              failure_threshold INTEGER NOT NULL,
              open_duration_seconds INTEGER NOT NULL,
              half_open_max_probes INTEGER NOT NULL,
              consecutive_failures INTEGER NOT NULL DEFAULT 0,
              probe_in_flight INTEGER NOT NULL DEFAULT 0,
              opened_at TIMESTAMPTZ,
              open_until TIMESTAMPTZ,
              last_failure_at TIMESTAMPTZ,
              last_success_at TIMESTAMPTZ,
              updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
            )
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_provider_circuit_permits (
              permit_token UUID PRIMARY KEY,
              provider_name VARCHAR(80) NOT NULL REFERENCES sb_notification_provider_circuits(provider_name),
              permit_type VARCHAR(16) NOT NULL CHECK (permit_type IN ('NORMAL','PROBE')),
              status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE','SUCCESS','FAILURE','UNKNOWN')),
              worker_id VARCHAR(120) NOT NULL,
              acquired_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
              expires_at TIMESTAMPTZ NOT NULL,
              completed_at TIMESTAMPTZ
            )
            """);
        jdbc.execute("""
            CREATE INDEX IF NOT EXISTS ix_sb_provider_circuit_permits_expiry
            ON sb_notification_provider_circuit_permits(status, expires_at)
            """);
    }

    @Transactional
    void register(String provider, int threshold, int openSeconds, int probes) {
        jdbc.update("""
            INSERT INTO sb_notification_provider_circuits
              (provider_name,state,failure_threshold,open_duration_seconds,half_open_max_probes)
            VALUES (?,'CLOSED',?,?,?)
            ON CONFLICT (provider_name) DO UPDATE SET
              failure_threshold=EXCLUDED.failure_threshold,
              open_duration_seconds=EXCLUDED.open_duration_seconds,
              half_open_max_probes=EXCLUDED.half_open_max_probes,
              updated_at=NOW()
            """, provider, threshold, openSeconds, probes);
    }

    @Transactional
    PermitResult acquire(String provider, String worker, int leaseSeconds) {
        List<CircuitRow> rows = jdbc.query("""
            SELECT provider_name,state,failure_threshold,open_duration_seconds,
                   half_open_max_probes,consecutive_failures,probe_in_flight,open_until
            FROM sb_notification_provider_circuits WHERE provider_name=? FOR UPDATE
            """, (rs, row) -> new CircuitRow(
                rs.getString("provider_name"), rs.getString("state"),
                rs.getInt("failure_threshold"), rs.getInt("open_duration_seconds"),
                rs.getInt("half_open_max_probes"), rs.getInt("consecutive_failures"),
                rs.getInt("probe_in_flight"),
                rs.getTimestamp("open_until") == null ? null : rs.getTimestamp("open_until").toInstant()),
            provider);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Provider circuit not registered.");
        CircuitRow circuit = rows.get(0);
        String state = circuit.state();

        if ("OPEN".equals(state)) {
            if (circuit.openUntil() == null || circuit.openUntil().isAfter(Instant.now())) {
                return PermitResult.denied(provider, "OPEN", circuit.openUntil(),
                    "Provider circuit is open; requests are blocked.");
            }
            jdbc.update("""
                UPDATE sb_notification_provider_circuits
                SET state='HALF_OPEN',probe_in_flight=0,updated_at=NOW()
                WHERE provider_name=?
                """, provider);
            state = "HALF_OPEN";
        }

        String permitType;
        if ("HALF_OPEN".equals(state)) {
            int active = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sb_notification_provider_circuit_permits
                WHERE provider_name=? AND permit_type='PROBE' AND status='ACTIVE'
                  AND expires_at > NOW()
                """, Integer.class, provider);
            if (active >= circuit.halfOpenMaxProbes()) {
                return PermitResult.denied(provider, "HALF_OPEN", null,
                    "Half-open probe capacity is currently occupied.");
            }
            permitType = "PROBE";
            jdbc.update("""
                UPDATE sb_notification_provider_circuits
                SET probe_in_flight=?,updated_at=NOW() WHERE provider_name=?
                """, active + 1, provider);
        } else {
            permitType = "NORMAL";
        }

        UUID token = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO sb_notification_provider_circuit_permits
              (permit_token,provider_name,permit_type,status,worker_id,expires_at)
            VALUES (?,?,?,'ACTIVE',?,NOW() + (? * INTERVAL '1 second'))
            """, token, provider, permitType, worker, leaseSeconds);
        return PermitResult.granted(provider, token, permitType,
            Instant.now().plusSeconds(leaseSeconds), "Permit granted. Report the provider outcome.");
    }

    @Transactional
    void report(String provider, UUID token, String worker, String outcome) {
        List<PermitRow> permits = jdbc.query("""
            SELECT permit_type,status FROM sb_notification_provider_circuit_permits
            WHERE permit_token=? AND provider_name=? AND worker_id=? FOR UPDATE
            """, (rs, row) -> new PermitRow(rs.getString("permit_type"), rs.getString("status")),
            token, provider, worker);
        if (permits.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Permit not found.");
        PermitRow permit = permits.get(0);
        if (!"ACTIVE".equals(permit.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Permit has already been completed or expired.");
        }

        List<CircuitRow> circuits = jdbc.query("""
            SELECT provider_name,state,failure_threshold,open_duration_seconds,
                   half_open_max_probes,consecutive_failures,probe_in_flight,open_until
            FROM sb_notification_provider_circuits WHERE provider_name=? FOR UPDATE
            """, (rs, row) -> new CircuitRow(
                rs.getString("provider_name"), rs.getString("state"), rs.getInt("failure_threshold"),
                rs.getInt("open_duration_seconds"), rs.getInt("half_open_max_probes"),
                rs.getInt("consecutive_failures"), rs.getInt("probe_in_flight"),
                rs.getTimestamp("open_until") == null ? null : rs.getTimestamp("open_until").toInstant()),
            provider);
        if (circuits.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Circuit not found.");

        if ("UNKNOWN".equals(outcome)) {
            jdbc.update("""
                UPDATE sb_notification_provider_circuit_permits
                SET status='UNKNOWN',completed_at=NOW() WHERE permit_token=?
                """, token);
            if ("PROBE".equals(permit.permitType())) {
                jdbc.update("""
                    UPDATE sb_notification_provider_circuits
                    SET probe_in_flight=GREATEST(probe_in_flight-1,0),updated_at=NOW()
                    WHERE provider_name=?
                    """, provider);
            }
            return; // An ambiguous outcome does not count as success or failure.
        }

        jdbc.update("""
            UPDATE sb_notification_provider_circuit_permits
            SET status=?,completed_at=NOW() WHERE permit_token=?
            """, outcome, token);

        CircuitRow circuit = circuits.get(0);
        if ("SUCCESS".equals(outcome)) {
            if ("PROBE".equals(permit.permitType()) || "HALF_OPEN".equals(circuit.state())) {
                jdbc.update("""
                    UPDATE sb_notification_provider_circuits
                    SET state='CLOSED',consecutive_failures=0,probe_in_flight=0,
                        opened_at=NULL,open_until=NULL,last_success_at=NOW(),updated_at=NOW()
                    WHERE provider_name=?
                    """, provider);
            } else {
                jdbc.update("""
                    UPDATE sb_notification_provider_circuits
                    SET consecutive_failures=0,last_success_at=NOW(),updated_at=NOW()
                    WHERE provider_name=?
                    """, provider);
            }
        } else if ("FAILURE".equals(outcome)) {
            int failures = circuit.consecutiveFailures() + 1;
            boolean open = "PROBE".equals(permit.permitType()) ||
                "HALF_OPEN".equals(circuit.state()) || failures >= circuit.failureThreshold();
            jdbc.update("""
                UPDATE sb_notification_provider_circuits
                SET state=?,consecutive_failures=?,probe_in_flight=CASE WHEN ? THEN 0
                    ELSE GREATEST(probe_in_flight-1,0) END,
                    opened_at=CASE WHEN ? THEN NOW() ELSE opened_at END,
                    open_until=CASE WHEN ? THEN NOW() + (open_duration_seconds * INTERVAL '1 second')
                                    ELSE open_until END,
                    last_failure_at=NOW(),updated_at=NOW()
                WHERE provider_name=?
                """, open ? "OPEN" : circuit.state(), failures, open, open, open, provider);
        }
    }

    @Transactional
    int expirePermits() {
        List<String> probeProviders = jdbc.query("""
            UPDATE sb_notification_provider_circuit_permits
            SET status='UNKNOWN',completed_at=NOW()
            WHERE status='ACTIVE' AND expires_at < NOW() AND permit_type='PROBE'
            RETURNING provider_name
            """, (rs, row) -> rs.getString(1));
        jdbc.update("""
            UPDATE sb_notification_provider_circuit_permits
            SET status='UNKNOWN',completed_at=NOW()
            WHERE status='ACTIVE' AND expires_at < NOW() AND permit_type='NORMAL'
            """);
        for (String provider : probeProviders) {
            jdbc.update("""
                UPDATE sb_notification_provider_circuits
                SET probe_in_flight=GREATEST(probe_in_flight-1,0),updated_at=NOW()
                WHERE provider_name=?
                """, provider);
        }
        return probeProviders.size();
    }

    List<CircuitView> list() {
        return jdbc.query("""
            SELECT c.provider_name,c.state,c.failure_threshold,c.open_duration_seconds,
                   c.half_open_max_probes,c.consecutive_failures,c.probe_in_flight,
                   c.opened_at,c.open_until,c.last_failure_at,c.last_success_at,c.updated_at,
                   (SELECT COUNT(*) FROM sb_notification_provider_circuit_permits p
                    WHERE p.provider_name=c.provider_name AND p.status='ACTIVE'
                      AND p.expires_at>NOW()) AS active_permits
            FROM sb_notification_provider_circuits c ORDER BY c.provider_name
            """, (rs, row) -> new CircuitView(
                rs.getString("provider_name"),rs.getString("state"),
                rs.getInt("failure_threshold"),rs.getInt("open_duration_seconds"),
                rs.getInt("half_open_max_probes"),rs.getInt("consecutive_failures"),
                rs.getInt("probe_in_flight"),rs.getLong("active_permits"),
                instant(rs, "opened_at"),instant(rs, "open_until"),
                instant(rs, "last_failure_at"),instant(rs, "last_success_at"),
                rs.getTimestamp("updated_at").toInstant()));
    }

    private Instant instant(java.sql.ResultSet rs, String name) throws java.sql.SQLException {
        return rs.getTimestamp(name) == null ? null : rs.getTimestamp(name).toInstant();
    }

    private record CircuitRow(String provider, String state, int failureThreshold,
        int openDurationSeconds, int halfOpenMaxProbes, int consecutiveFailures,
        int probeInFlight, Instant openUntil) {}
    private record PermitRow(String permitType, String status) {}
}

@Service
class ProviderCircuitBreakerService {
    private final ProviderCircuitRepository repository;

    ProviderCircuitBreakerService(ProviderCircuitRepository repository) {
        this.repository = repository;
    }

    @PostConstruct
    void initialize() {
        repository.initialize();
    }

    void register(RegisterCircuitRequest request) {
        repository.register(request.providerName(), request.failureThreshold(),
            request.openDurationSeconds(), request.halfOpenMaxProbes());
    }

    PermitResult acquire(String provider, String worker, int leaseSeconds) {
        return repository.acquire(provider, worker, leaseSeconds);
    }

    void report(String provider, UUID token, String worker, String outcome) {
        repository.report(provider, token, worker, outcome);
    }

    List<CircuitView> list() {
        return repository.list();
    }

    int expirePermits() {
        return repository.expirePermits();
    }
}

@RestController
@RequestMapping("/api/provider-circuits")
class ProviderCircuitBreakerController {
    private final ProviderCircuitBreakerService service;

    ProviderCircuitBreakerController(ProviderCircuitBreakerService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    MapResponse register(@Valid @RequestBody RegisterCircuitRequest request) {
        service.register(request);
        return new MapResponse("registered", "Provider circuit configuration saved.");
    }

    @GetMapping
    List<CircuitView> list() {
        return service.list();
    }

    @PostMapping("/{provider}/permits")
    PermitResult acquire(
            @PathVariable @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String provider,
            @Valid @RequestBody AcquirePermitRequest request) {
        return service.acquire(provider, request.workerId(), request.leaseSeconds());
    }

    @PostMapping("/{provider}/permits/{token}/outcome")
    MapResponse report(
            @PathVariable @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String provider,
            @PathVariable UUID token,
            @RequestHeader("X-Worker-Id")
                @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,120}") String worker,
            @Valid @RequestBody PermitOutcomeRequest request) {
        service.report(provider, token, worker, request.outcome());
        return new MapResponse("recorded", "Provider permit outcome recorded.");
    }

    @PostMapping("/expire-permits")
    MapResponse expire() {
        int count = service.expirePermits();
        return new MapResponse("expired", count + " expired probe permit(s) marked UNKNOWN.");
    }
}

record RegisterCircuitRequest(
    @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String providerName,
    @Min(1) @Max(100) int failureThreshold,
    @Min(10) @Max(86400) int openDurationSeconds,
    @Min(1) @Max(20) int halfOpenMaxProbes) {}

record AcquirePermitRequest(
    @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,120}") String workerId,
    @Min(10) @Max(900) int leaseSeconds) {}

record PermitOutcomeRequest(
    @NotBlank @Pattern(regexp = "SUCCESS|FAILURE|UNKNOWN") String outcome) {}

record PermitResult(boolean granted, String providerName, String circuitState,
                    UUID permitToken, String permitType, Instant expiresAt, String message) {
    static PermitResult denied(String provider, String state, Instant until, String message) {
        return new PermitResult(false, provider, state, null, null, until, message);
    }
    static PermitResult granted(String provider, UUID token, String type, Instant expiry, String message) {
        return new PermitResult(true, provider, type.equals("PROBE") ? "HALF_OPEN" : "CLOSED",
            token, type, expiry, message);
    }
}

record CircuitView(String providerName, String state, int failureThreshold,
                   int openDurationSeconds, int halfOpenMaxProbes, int consecutiveFailures,
                   int probesInFlight, long activePermits, Instant openedAt, Instant openUntil,
                   Instant lastFailureAt, Instant lastSuccessAt, Instant updatedAt) {}

record MapResponse(String status, String message) {}
