/*
 * Program 238: Spring Boot PostgreSQL Backup Recovery Incident SLA Monitoring Engine
 *
 * Java 17+, Spring Boot 3.x:
 *   spring-boot-starter-web, spring-boot-starter-jdbc,
 *   spring-boot-starter-security, spring-boot-starter-validation,
 *   PostgreSQL JDBC driver.
 *
 * Configuration:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   app.incident-sla.enabled=true
 *   app.incident-sla.fixed-delay-ms=60000
 *   app.incident-sla.batch-size=200
 *
 * APIs (HTTP Basic authentication):
 *   GET  /api/recovery-incident-sla/policies
 *   PUT  /api/recovery-incident-sla/policies
 *   GET  /api/recovery-incident-sla/dashboard
 *   GET  /api/recovery-incident-sla/incidents?limit=100
 *   GET  /api/recovery-incident-sla/incidents/{id}
 *   POST /api/recovery-incident-sla/evaluate
 *   GET  /api/recovery-incident-sla/evaluations?limit=50
 *
 * Existing tables:
 *   sb_users(username,password_hash)
 *   sb_recovery_incidents(id,priority,status,created_at,updated_at,resolved_at)
 *
 * New tables are specified in the SQL section below.
 *
 * SLA semantics:
 *   - Response deadline = incident creation + response_target_minutes.
 *   - Resolution deadline = incident creation + resolution_target_minutes.
 *   - Acknowledgement is represented by first_response_at, which this program
 *     records explicitly through POST /incidents/{id}/first-response.
 *   - Resolution is taken from resolved_at on the incident record.
 *   - Breach flags are evaluated against current time for unresolved objectives.
 *   - Calendar elapsed minutes are used. Business-hour calendars and holidays
 *     are intentionally outside this sample.
 *
 * This program monitors and snapshots SLA state. It does not automatically
 * resolve incidents or change incident priority.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(IncidentSlaProperties.class)
public class JDBCFunctionSpringBootBackupRecoveryIncidentSLAMonitoringEngineDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryIncidentSLAMonitoringEngineDemo.class,
                args);
    }
}

@ConfigurationProperties(prefix = "app.incident-sla")
record IncidentSlaProperties(boolean enabled, long fixedDelayMs, int batchSize) {}

@Configuration
class IncidentSlaSecurityConfiguration {
    @Bean
    UserDetailsService incidentSlaUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("INCIDENT_SLA_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain incidentSlaSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-incident-sla/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record IncidentSlaPolicy(long id, String priority,
        int responseTargetMinutes, int resolutionTargetMinutes, boolean enabled) {}

record IncidentSlaPolicyRequest(
        @NotBlank @Size(max = 20) String priority,
        @Min(1) @Max(10080) int responseTargetMinutes,
        @Min(1) @Max(43200) int resolutionTargetMinutes,
        boolean enabled) {}

record FirstResponseRequest(@NotBlank @Size(max = 500) String note) {}

record IncidentSlaStatus(long incidentId, String priority, String incidentStatus,
        Instant createdAt, Instant firstResponseAt, Instant resolvedAt,
        Instant responseDeadline, Instant resolutionDeadline,
        String responseState, String resolutionState,
        Long responseElapsedMinutes, Long resolutionElapsedMinutes) {}

record IncidentSlaDashboard(long totalIncidents, long responseBreaches,
        long resolutionBreaches, long responseCompliant,
        long resolutionCompliant, double responseCompliancePercent,
        double resolutionCompliancePercent) {}

record IncidentSlaEvaluation(long id, Instant evaluatedAt,
        int incidentsEvaluated, int responseBreaches,
        int resolutionBreaches, String status, String errorSummary) {}

record SlaIncidentRow(long id, String priority, String status,
        Instant createdAt, Instant firstResponseAt, Instant resolvedAt) {}

@Repository
class IncidentSlaRepository {
    private final JdbcTemplate jdbc;

    IncidentSlaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<IncidentSlaPolicy> policies() {
        return jdbc.query("""
                SELECT id,priority,response_target_minutes,
                       resolution_target_minutes,enabled
                FROM sb_recovery_incident_sla_policies
                ORDER BY priority
                """, (rs, row) -> new IncidentSlaPolicy(rs.getLong("id"),
                rs.getString("priority"), rs.getInt("response_target_minutes"),
                rs.getInt("resolution_target_minutes"), rs.getBoolean("enabled")));
    }

    void savePolicy(IncidentSlaPolicyRequest request) {
        jdbc.update("""
                INSERT INTO sb_recovery_incident_sla_policies
                  (priority,response_target_minutes,resolution_target_minutes,
                   enabled,updated_at)
                VALUES (?,?,?,?,CURRENT_TIMESTAMP)
                ON CONFLICT (priority) DO UPDATE SET
                  response_target_minutes=EXCLUDED.response_target_minutes,
                  resolution_target_minutes=EXCLUDED.resolution_target_minutes,
                  enabled=EXCLUDED.enabled,updated_at=CURRENT_TIMESTAMP
                """, request.priority(), request.responseTargetMinutes(),
                request.resolutionTargetMinutes(), request.enabled());
    }

    List<SlaIncidentRow> incidents(int limit) {
        return jdbc.query("""
                SELECT id,priority,status,created_at,first_response_at,resolved_at
                FROM sb_recovery_incidents
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapIncident(rs), limit);
    }

    SlaIncidentRow incident(long id) {
        List<SlaIncidentRow> rows = jdbc.query("""
                SELECT id,priority,status,created_at,first_response_at,resolved_at
                FROM sb_recovery_incidents WHERE id=?
                """, (rs, row) -> mapIncident(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    int recordFirstResponse(long id, String actor, String note) {
        int changed = jdbc.update("""
                UPDATE sb_recovery_incidents
                SET first_response_at=COALESCE(first_response_at,CURRENT_TIMESTAMP),
                    updated_at=CURRENT_TIMESTAMP,version=version+1
                WHERE id=? AND status NOT IN ('RESOLVED','CLOSED')
                """, id);
        if (changed == 1) {
            jdbc.update("""
                    INSERT INTO sb_recovery_incident_audit
                      (incident_id,actor_username,event_type,details,created_at)
                    VALUES (?,?,'FIRST_RESPONSE_RECORDED',?,CURRENT_TIMESTAMP)
                    """, id, actor, "First response recorded: " + safe(note));
        }
        return changed;
    }

    IncidentSlaDashboard dashboard() {
        List<IncidentSlaStatus> rows = evaluateRows();
        long total = rows.size();
        long responseBreaches = rows.stream()
                .filter(r -> "BREACHED".equals(r.responseState())).count();
        long resolutionBreaches = rows.stream()
                .filter(r -> "BREACHED".equals(r.resolutionState())).count();
        long responseApplicable = rows.stream()
                .filter(r -> !"NOT_CONFIGURED".equals(r.responseState())).count();
        long resolutionApplicable = rows.stream()
                .filter(r -> !"NOT_CONFIGURED".equals(r.resolutionState())).count();
        long responseCompliant = rows.stream()
                .filter(r -> "MET".equals(r.responseState())).count();
        long resolutionCompliant = rows.stream()
                .filter(r -> "MET".equals(r.resolutionState())).count();
        return new IncidentSlaDashboard(total, responseBreaches, resolutionBreaches,
                responseCompliant, resolutionCompliant,
                percent(responseCompliant, responseApplicable),
                percent(resolutionCompliant, resolutionApplicable));
    }

    List<IncidentSlaStatus> evaluateRows() {
        return jdbc.query("""
                SELECT i.id,i.priority,i.status,i.created_at,i.first_response_at,
                       i.resolved_at,p.response_target_minutes,
                       p.resolution_target_minutes,p.enabled
                FROM sb_recovery_incidents i
                LEFT JOIN sb_recovery_incident_sla_policies p
                  ON p.priority=i.priority
                ORDER BY i.created_at DESC,i.id DESC
                """, (rs, row) -> mapStatus(rs));
    }

    long startEvaluation() {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_incident_sla_evaluations
                  (evaluated_at,status)
                VALUES (CURRENT_TIMESTAMP,'RUNNING') RETURNING id
                """, Long.class);
        if (id == null) throw new IllegalStateException("Could not create evaluation.");
        return id;
    }

    void finishEvaluation(long id, int evaluated, int responseBreaches,
            int resolutionBreaches, String status, String error) {
        jdbc.update("""
                UPDATE sb_recovery_incident_sla_evaluations
                SET incidents_evaluated=?,response_breaches=?,resolution_breaches=?,
                    status=?,error_summary=?,completed_at=CURRENT_TIMESTAMP
                WHERE id=?
                """, evaluated, responseBreaches, resolutionBreaches,
                status, safe(error), id);
    }

    List<IncidentSlaEvaluation> evaluations(int limit) {
        return jdbc.query("""
                SELECT id,evaluated_at,incidents_evaluated,response_breaches,
                       resolution_breaches,status,error_summary
                FROM sb_recovery_incident_sla_evaluations
                ORDER BY evaluated_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapEvaluation(rs), limit);
    }

    private static SlaIncidentRow mapIncident(ResultSet rs) throws SQLException {
        return new SlaIncidentRow(rs.getLong("id"), rs.getString("priority"),
                rs.getString("status"), rs.getTimestamp("created_at").toInstant(),
                instant(rs.getTimestamp("first_response_at")),
                instant(rs.getTimestamp("resolved_at")));
    }

    private static IncidentSlaStatus mapStatus(ResultSet rs) throws SQLException {
        Instant created = rs.getTimestamp("created_at").toInstant();
        Instant firstResponse = instant(rs.getTimestamp("first_response_at"));
        Instant resolved = instant(rs.getTimestamp("resolved_at"));
        boolean configured = rs.getObject("enabled") != null && rs.getBoolean("enabled");
        if (!configured) {
            return new IncidentSlaStatus(rs.getLong("id"), rs.getString("priority"),
                    rs.getString("status"), created, firstResponse, resolved,
                    null, null, "NOT_CONFIGURED", "NOT_CONFIGURED", null, null);
        }
        int responseTarget = rs.getInt("response_target_minutes");
        int resolutionTarget = rs.getInt("resolution_target_minutes");
        Instant responseDeadline = created.plus(Duration.ofMinutes(responseTarget));
        Instant resolutionDeadline = created.plus(Duration.ofMinutes(resolutionTarget));
        Instant now = Instant.now();
        String responseState = firstResponse != null
                ? (firstResponse.isAfter(responseDeadline) ? "BREACHED" : "MET")
                : (now.isAfter(responseDeadline) ? "BREACHED" : "AT_RISK");
        String resolutionState = resolved != null
                ? (resolved.isAfter(resolutionDeadline) ? "BREACHED" : "MET")
                : (now.isAfter(resolutionDeadline) ? "BREACHED" : "AT_RISK");
        Long responseElapsed = firstResponse == null ? null
                : Duration.between(created, firstResponse).toMinutes();
        Long resolutionElapsed = resolved == null ? null
                : Duration.between(created, resolved).toMinutes();
        return new IncidentSlaStatus(rs.getLong("id"), rs.getString("priority"),
                rs.getString("status"), created, firstResponse, resolved,
                responseDeadline, resolutionDeadline, responseState,
                resolutionState, responseElapsed, resolutionElapsed);
    }

    private static IncidentSlaEvaluation mapEvaluation(ResultSet rs) throws SQLException {
        Timestamp completed = rs.getTimestamp("completed_at");
        return new IncidentSlaEvaluation(rs.getLong("id"),
                rs.getTimestamp("evaluated_at").toInstant(),
                rs.getInt("incidents_evaluated"), rs.getInt("response_breaches"),
                rs.getInt("resolution_breaches"), rs.getString("status"),
                rs.getString("error_summary"));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static double percent(long numerator, long denominator) {
        return denominator == 0 ? 0.0
                : Math.round((numerator * 10000.0) / denominator) / 100.0;
    }

    private static String safe(String value) {
        if (value == null) return null;
        String cleaned = value.replaceAll("[\\r\\n\\t]", " ");
        return cleaned.substring(0, Math.min(500, cleaned.length()));
    }
}

@Service
class IncidentSlaService {
    private static final Set<String> PRIORITIES =
            Set.of("CRITICAL", "HIGH", "MEDIUM", "LOW");
    private final IncidentSlaRepository repository;
    private final IncidentSlaProperties properties;

    IncidentSlaService(IncidentSlaRepository repository,
                       IncidentSlaProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${app.incident-sla.fixed-delay-ms:60000}")
    public void scheduledEvaluation() {
        if (properties.enabled()) evaluate();
    }

    List<IncidentSlaPolicy> policies() {
        return repository.policies();
    }

    void savePolicy(IncidentSlaPolicyRequest request) {
        String priority = request.priority().trim().toUpperCase(Locale.ROOT);
        if (!PRIORITIES.contains(priority)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported incident priority.");
        }
        if (request.responseTargetMinutes() > request.resolutionTargetMinutes()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Response target must not exceed resolution target.");
        }
        repository.savePolicy(new IncidentSlaPolicyRequest(priority,
                request.responseTargetMinutes(), request.resolutionTargetMinutes(),
                request.enabled()));
    }

    IncidentSlaDashboard dashboard() {
        return repository.dashboard();
    }

    List<IncidentSlaStatus> incidents(int limit) {
        return repository.evaluateRows().stream().limit(bounded(limit, 500)).toList();
    }

    IncidentSlaStatus incident(long id) {
        SlaIncidentRow row = repository.incident(id);
        if (row == null) throw notFound();
        return repository.evaluateRows().stream()
                .filter(item -> item.incidentId() == id).findFirst()
                .orElseThrow(IncidentSlaService::notFound);
    }

    void recordFirstResponse(long id, FirstResponseRequest request, String actor) {
        if (repository.incident(id) == null) throw notFound();
        if (repository.recordFirstResponse(id, actor, request.note()) != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Cannot record a first response for a resolved or closed incident.");
        }
    }

    IncidentSlaEvaluation evaluate() {
        long runId = repository.startEvaluation();
        try {
            List<IncidentSlaStatus> rows = repository.evaluateRows();
            int responseBreaches = (int) rows.stream()
                    .filter(r -> "BREACHED".equals(r.responseState())).count();
            int resolutionBreaches = (int) rows.stream()
                    .filter(r -> "BREACHED".equals(r.resolutionState())).count();
            repository.finishEvaluation(runId, rows.size(), responseBreaches,
                    resolutionBreaches, "COMPLETED", null);
        } catch (Exception e) {
            repository.finishEvaluation(runId, 0, 0, 0, "FAILED", e.getMessage());
            throw e;
        }
        return repository.evaluations(1).get(0);
    }

    List<IncidentSlaEvaluation> evaluations(int limit) {
        return repository.evaluations(bounded(limit, 200));
    }

    private static int bounded(int value, int max) {
        return Math.max(1, Math.min(value, max));
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Incident not found.");
    }
}

@RestController
@RequestMapping("/api/recovery-incident-sla")
class IncidentSlaController {
    private final IncidentSlaService service;

    IncidentSlaController(IncidentSlaService service) {
        this.service = service;
    }

    @GetMapping("/policies")
    List<IncidentSlaPolicy> policies() {
        return service.policies();
    }

    @PutMapping("/policies")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void savePolicy(@Valid @RequestBody IncidentSlaPolicyRequest request) {
        service.savePolicy(request);
    }

    @GetMapping("/dashboard")
    IncidentSlaDashboard dashboard() {
        return service.dashboard();
    }

    @GetMapping("/incidents")
    List<IncidentSlaStatus> incidents(@RequestParam(defaultValue = "100") int limit) {
        return service.incidents(limit);
    }

    @GetMapping("/incidents/{id}")
    IncidentSlaStatus incident(@PathVariable long id) {
        return service.incident(id);
    }

    @PostMapping("/incidents/{id}/first-response")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void firstResponse(@PathVariable long id,
            @Valid @RequestBody FirstResponseRequest request,
            org.springframework.security.core.Authentication authentication) {
        service.recordFirstResponse(id, request, authentication.getName());
    }

    @PostMapping("/evaluate")
    IncidentSlaEvaluation evaluate() {
        return service.evaluate();
    }

    @GetMapping("/evaluations")
    List<IncidentSlaEvaluation> evaluations(
            @RequestParam(defaultValue = "50") int limit) {
        return service.evaluations(limit);
    }
}

/*
 * PostgreSQL schema:
 *
 * -- Program 237 schema extension: record the first response timestamp.
 * ALTER TABLE sb_recovery_incidents
 *   ADD COLUMN IF NOT EXISTS first_response_at TIMESTAMPTZ;
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_incident_sla_policies (
 *   id BIGSERIAL PRIMARY KEY,
 *   priority VARCHAR(20) NOT NULL UNIQUE
 *     CHECK (priority IN ('CRITICAL','HIGH','MEDIUM','LOW')),
 *   response_target_minutes INTEGER NOT NULL CHECK (response_target_minutes > 0),
 *   resolution_target_minutes INTEGER NOT NULL
 *     CHECK (resolution_target_minutes >= response_target_minutes),
 *   enabled BOOLEAN NOT NULL DEFAULT TRUE,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_incident_sla_evaluations (
 *   id BIGSERIAL PRIMARY KEY,
 *   evaluated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   completed_at TIMESTAMPTZ,
 *   incidents_evaluated INTEGER NOT NULL DEFAULT 0,
 *   response_breaches INTEGER NOT NULL DEFAULT 0,
 *   resolution_breaches INTEGER NOT NULL DEFAULT 0,
 *   status VARCHAR(20) NOT NULL
 *     CHECK (status IN ('RUNNING','COMPLETED','FAILED')),
 *   error_summary VARCHAR(500)
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_incident_sla_evaluations_time
 *   ON sb_recovery_incident_sla_evaluations(evaluated_at DESC);
 *
 * Example policies:
 * INSERT INTO sb_recovery_incident_sla_policies
 *   (priority,response_target_minutes,resolution_target_minutes)
 * VALUES ('CRITICAL',15,240),('HIGH',30,480),
 *        ('MEDIUM',120,2880),('LOW',480,10080)
 * ON CONFLICT (priority) DO NOTHING;
 *
 * Integration notes:
 * - Program 237 must be migrated to include first_response_at.
 * - The Program 237 incident status should use OPEN, IN_PROGRESS, RESOLVED,
 *   CLOSED. Only RESOLVED records with resolved_at count as resolved for SLA.
 * - First-response capture is explicit; merely assigning an owner does not
 *   count as acknowledgement.
 * - Current dashboard counts all incidents in the returned query window only
 *   if callers use the incident list endpoint; dashboard itself evaluates the
 *   full incident table. Add pagination/aggregation SQL for large installations.
 * - SLA percentages use applicable configured objectives as denominator.
 *   AT_RISK objectives are neither MET nor BREACHED, so the displayed
 *   compliance percentage is based on completed outcomes only.
 * - The scheduled evaluator stores snapshots but does not send breach alerts.
 * - Add business calendars, pause rules, escalation integration, role-based
 *   policy administration, and integration tests before production.
 */
