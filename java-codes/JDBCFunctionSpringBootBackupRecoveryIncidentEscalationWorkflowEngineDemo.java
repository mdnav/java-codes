/*
 * Program 240: Spring Boot PostgreSQL Backup Recovery Incident Escalation Workflow Engine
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
 *   app.incident-escalation.enabled=true
 *   app.incident-escalation.fixed-delay-ms=60000
 *   app.incident-escalation.batch-size=100
 *
 * HTTP Basic authenticated APIs:
 *   GET  /api/recovery-incident-escalations/policies
 *   PUT  /api/recovery-incident-escalations/policies
 *   POST /api/recovery-incident-escalations/incidents/{incidentId}/start
 *   POST /api/recovery-incident-escalations/incidents/{incidentId}/acknowledge
 *   GET  /api/recovery-incident-escalations/incidents/{incidentId}
 *   GET  /api/recovery-incident-escalations/incidents/{incidentId}/history
 *   POST /api/recovery-incident-escalations/evaluate
 *   GET  /api/recovery-incident-escalations/instances?status=ACTIVE&limit=100
 *
 * Existing schema expected:
 *   sb_users(username,password_hash)
 *   sb_recovery_incidents(id,priority,status,owner_username,created_at,
 *                         first_response_at,resolved_at)
 *   Program 239 SLA alert event table is not required by this engine.
 *
 * Workflow:
 *   - A policy defines ordered escalation levels for each incident priority.
 *   - Starting an escalation creates one active workflow instance per incident.
 *   - Each level has an elapsed-minute delay from workflow start.
 *   - Acknowledgement stops further escalation for that workflow.
 *   - Scheduled evaluation advances at most one overdue level per run.
 *   - A workflow becomes COMPLETE after the final level is dispatched.
 *   - Escalation records are durable; dispatch is represented by an event
 *     record for integration with a notification adapter.
 *
 * This demo does not send email or call external messaging services. A separate
 * worker can consume PENDING dispatch events and deliver them with its own
 * retry and idempotency strategy.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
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
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(IncidentEscalationProperties.class)
public class JDBCFunctionSpringBootBackupRecoveryIncidentEscalationWorkflowEngineDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryIncidentEscalationWorkflowEngineDemo.class,
                args);
    }
}

@ConfigurationProperties(prefix = "app.incident-escalation")
record IncidentEscalationProperties(boolean enabled, long fixedDelayMs, int batchSize) {}

@Configuration
class IncidentEscalationSecurityConfiguration {
    @Bean
    UserDetailsService incidentEscalationUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("INCIDENT_ESCALATION_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain incidentEscalationSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-incident-escalations/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record EscalationPolicy(long id, String priority, boolean enabled) {}
record EscalationLevel(long id, long policyId, int levelNumber,
        int delayMinutes, String targetRole, String targetUsername) {}
record EscalationPolicyRequest(@NotBlank @Size(max = 20) String priority,
        boolean enabled, @NotNull @Size(min = 1, max = 8)
        List<@Valid EscalationLevelRequest> levels) {}
record EscalationLevelRequest(@Min(1) @Max(8) int levelNumber,
        @Min(0) @Max(10080) int delayMinutes,
        @NotBlank @Size(max = 60) String targetRole,
        @Size(max = 80) String targetUsername) {}
record StartEscalationRequest(@Size(max = 500) String reason) {}
record AcknowledgeEscalationRequest(@Size(max = 1000) String note) {}
record EscalationInstance(long id, long incidentId, String priority,
        String status, int currentLevel, Instant startedAt,
        Instant nextEscalationAt, String acknowledgedBy,
        Instant acknowledgedAt, Instant completedAt, String startReason,
        long version) {}
record EscalationDispatchEvent(long id, long instanceId, long incidentId,
        int levelNumber, String targetRole, String targetUsername,
        String status, Instant createdAt) {}
record EscalationHistoryEntry(long id, long instanceId, String eventType,
        int levelNumber, String actorUsername, String details, Instant createdAt) {}
record EscalationWorkflowView(EscalationInstance instance,
        List<EscalationDispatchEvent> dispatchEvents,
        List<EscalationHistoryEntry> history) {}

@Repository
class IncidentEscalationRepository {
    private final JdbcTemplate jdbc;

    IncidentEscalationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    String incidentPriority(long incidentId) {
        List<String> rows = jdbc.query(
                "SELECT priority FROM sb_recovery_incidents WHERE id=?",
                (rs, row) -> rs.getString(1), incidentId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    String incidentStatus(long incidentId) {
        List<String> rows = jdbc.query(
                "SELECT status FROM sb_recovery_incidents WHERE id=?",
                (rs, row) -> rs.getString(1), incidentId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    EscalationPolicy policy(String priority) {
        List<EscalationPolicy> rows = jdbc.query("""
                SELECT id,priority,enabled FROM sb_recovery_escalation_policies
                WHERE priority=?
                """, (rs, row) -> new EscalationPolicy(rs.getLong("id"),
                rs.getString("priority"), rs.getBoolean("enabled")), priority);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<EscalationPolicy> policies() {
        return jdbc.query("""
                SELECT id,priority,enabled FROM sb_recovery_escalation_policies
                ORDER BY priority
                """, (rs, row) -> new EscalationPolicy(rs.getLong("id"),
                rs.getString("priority"), rs.getBoolean("enabled")));
    }

    List<EscalationLevel> levels(long policyId) {
        return jdbc.query("""
                SELECT id,policy_id,level_number,delay_minutes,target_role,target_username
                FROM sb_recovery_escalation_levels
                WHERE policy_id=? ORDER BY level_number
                """, (rs, row) -> mapLevel(rs), policyId);
    }

    long savePolicy(EscalationPolicyRequest request) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_escalation_policies(priority,enabled,updated_at)
                VALUES (?,?,CURRENT_TIMESTAMP)
                ON CONFLICT(priority) DO UPDATE SET
                  enabled=EXCLUDED.enabled,updated_at=CURRENT_TIMESTAMP
                RETURNING id
                """, Long.class, request.priority(), request.enabled());
        if (id == null) throw new IllegalStateException("Policy save returned no ID.");
        jdbc.update("DELETE FROM sb_recovery_escalation_levels WHERE policy_id=?", id);
        for (EscalationLevelRequest level : request.levels()) {
            jdbc.update("""
                    INSERT INTO sb_recovery_escalation_levels
                      (policy_id,level_number,delay_minutes,target_role,target_username)
                    VALUES (?,?,?,?,?)
                    """, id, level.levelNumber(), level.delayMinutes(),
                    level.targetRole(), blankToNull(level.targetUsername()));
        }
        return id;
    }

    EscalationInstance start(long incidentId, String priority,
            String reason, String actor, int firstDelay) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_escalation_instances
                  (incident_id,priority,status,current_level,started_at,
                   next_escalation_at,start_reason,version)
                VALUES (?,?,'ACTIVE',0,CURRENT_TIMESTAMP,
                        CURRENT_TIMESTAMP + (? * INTERVAL '1 minute'),?,0)
                RETURNING id
                """, Long.class, incidentId, priority, firstDelay, safe(reason));
        if (id == null) throw new IllegalStateException("Workflow insert returned no ID.");
        history(id, "STARTED", 0, actor, "Escalation workflow started.");
        return instance(id);
    }

    EscalationInstance activeForIncident(long incidentId) {
        List<EscalationInstance> rows = jdbc.query("""
                SELECT id,incident_id,priority,status,current_level,started_at,
                       next_escalation_at,acknowledged_by,acknowledged_at,
                       completed_at,start_reason,version
                FROM sb_recovery_escalation_instances
                WHERE incident_id=? AND status='ACTIVE'
                ORDER BY id DESC LIMIT 1
                """, (rs, row) -> mapInstance(rs), incidentId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    EscalationInstance instance(long id) {
        List<EscalationInstance> rows = jdbc.query("""
                SELECT id,incident_id,priority,status,current_level,started_at,
                       next_escalation_at,acknowledged_by,acknowledged_at,
                       completed_at,start_reason,version
                FROM sb_recovery_escalation_instances WHERE id=?
                """, (rs, row) -> mapInstance(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<EscalationInstance> activeInstances(int limit) {
        return jdbc.query("""
                SELECT id,incident_id,priority,status,current_level,started_at,
                       next_escalation_at,acknowledged_by,acknowledged_at,
                       completed_at,start_reason,version
                FROM sb_recovery_escalation_instances
                WHERE status='ACTIVE' ORDER BY next_escalation_at,id LIMIT ?
                """, (rs, row) -> mapInstance(rs), limit);
    }

    int advance(long id, long expectedVersion, EscalationLevel next,
            boolean complete) {
        if (complete) {
            return jdbc.update("""
                    UPDATE sb_recovery_escalation_instances
                    SET status='COMPLETE',current_level=?,next_escalation_at=NULL,
                        completed_at=CURRENT_TIMESTAMP,version=version+1
                    WHERE id=? AND version=? AND status='ACTIVE'
                    """, next.levelNumber(), id, expectedVersion);
        }
        return jdbc.update("""
                UPDATE sb_recovery_escalation_instances
                SET current_level=?,next_escalation_at=
                    started_at + (? * INTERVAL '1 minute'),
                    version=version+1
                WHERE id=? AND version=? AND status='ACTIVE'
                """, next.levelNumber(), next.delayMinutes(), id, expectedVersion);
    }

    int acknowledge(long id, long expectedVersion, String actor, String note) {
        int changed = jdbc.update("""
                UPDATE sb_recovery_escalation_instances
                SET status='ACKNOWLEDGED',acknowledged_by=?,
                    acknowledged_at=CURRENT_TIMESTAMP,next_escalation_at=NULL,
                    version=version+1
                WHERE id=? AND version=? AND status='ACTIVE'
                """, actor, id, expectedVersion);
        if (changed == 1) history(id, "ACKNOWLEDGED", 0, actor, safe(note));
        return changed;
    }

    void createDispatch(EscalationInstance instance, EscalationLevel level) {
        jdbc.update("""
                INSERT INTO sb_recovery_escalation_dispatch_events
                  (instance_id,incident_id,level_number,target_role,target_username,
                   status,created_at)
                VALUES (?,?,?,?,?,'PENDING',CURRENT_TIMESTAMP)
                ON CONFLICT(instance_id,level_number) DO NOTHING
                """, instance.id(), instance.incidentId(), level.levelNumber(),
                level.targetRole(), level.targetUsername());
        history(instance.id(), "LEVEL_DISPATCH_QUEUED", level.levelNumber(),
                "system", "Escalation target: " + level.targetRole());
    }

    List<EscalationDispatchEvent> dispatchEvents(long instanceId) {
        return jdbc.query("""
                SELECT id,instance_id,incident_id,level_number,target_role,
                       target_username,status,created_at
                FROM sb_recovery_escalation_dispatch_events
                WHERE instance_id=? ORDER BY level_number,id
                """, (rs, row) -> new EscalationDispatchEvent(rs.getLong("id"),
                rs.getLong("instance_id"), rs.getLong("incident_id"),
                rs.getInt("level_number"), rs.getString("target_role"),
                rs.getString("target_username"), rs.getString("status"),
                rs.getTimestamp("created_at").toInstant()), instanceId);
    }

    void history(long instanceId, String type, int level, String actor, String details) {
        jdbc.update("""
                INSERT INTO sb_recovery_escalation_history
                  (instance_id,event_type,level_number,actor_username,details,created_at)
                VALUES (?,?,?,?,?,CURRENT_TIMESTAMP)
                """, instanceId, type, level, actor, safe(details));
    }

    List<EscalationHistoryEntry> history(long instanceId) {
        return jdbc.query("""
                SELECT id,instance_id,event_type,level_number,actor_username,
                       details,created_at
                FROM sb_recovery_escalation_history
                WHERE instance_id=? ORDER BY created_at,id
                """, (rs, row) -> new EscalationHistoryEntry(rs.getLong("id"),
                rs.getLong("instance_id"), rs.getString("event_type"),
                rs.getInt("level_number"), rs.getString("actor_username"),
                rs.getString("details"), rs.getTimestamp("created_at").toInstant()),
                instanceId);
    }

    private static EscalationLevel mapLevel(ResultSet rs) throws SQLException {
        return new EscalationLevel(rs.getLong("id"), rs.getLong("policy_id"),
                rs.getInt("level_number"), rs.getInt("delay_minutes"),
                rs.getString("target_role"), rs.getString("target_username"));
    }

    private static EscalationInstance mapInstance(ResultSet rs) throws SQLException {
        return new EscalationInstance(rs.getLong("id"), rs.getLong("incident_id"),
                rs.getString("priority"), rs.getString("status"),
                rs.getInt("current_level"), rs.getTimestamp("started_at").toInstant(),
                instant(rs.getTimestamp("next_escalation_at")),
                rs.getString("acknowledged_by"), instant(rs.getTimestamp("acknowledged_at")),
                instant(rs.getTimestamp("completed_at")), rs.getString("start_reason"),
                rs.getLong("version"));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String safe(String value) {
        if (value == null) return "";
        String cleaned = value.replaceAll("[\\r\\n\\t]", " ");
        return cleaned.substring(0, Math.min(1000, cleaned.length()));
    }
}

@Service
class IncidentEscalationService {
    private static final Set<String> PRIORITIES =
            Set.of("CRITICAL", "HIGH", "MEDIUM", "LOW");
    private final IncidentEscalationRepository repository;
    private final IncidentEscalationProperties properties;

    IncidentEscalationService(IncidentEscalationRepository repository,
                              IncidentEscalationProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    List<EscalationPolicy> policies() {
        return repository.policies();
    }

    List<EscalationLevel> levels(String priority) {
        EscalationPolicy policy = repository.policy(normalize(priority));
        if (policy == null) return List.of();
        return repository.levels(policy.id());
    }

    @Transactional
    void savePolicy(EscalationPolicyRequest request) {
        String priority = normalize(request.priority());
        if (!PRIORITIES.contains(priority)) badRequest("Unsupported priority.");
        List<EscalationLevelRequest> levels = request.levels();
        Set<Integer> numbers = new java.util.HashSet<>();
        int previousDelay = -1;
        for (EscalationLevelRequest level : levels.stream()
                .sorted(java.util.Comparator.comparingInt(EscalationLevelRequest::levelNumber))
                .toList()) {
            if (!numbers.add(level.levelNumber())) badRequest("Duplicate escalation level.");
            if (level.delayMinutes() < previousDelay) {
                badRequest("Escalation delays must be non-decreasing.");
            }
            previousDelay = level.delayMinutes();
        }
        if (numbers.size() != levels.size()
                || !numbers.contains(1)
                || numbers.size() != levels.stream()
                    .map(EscalationLevelRequest::levelNumber).max(Integer::compareTo).orElse(0)) {
            badRequest("Levels must be numbered consecutively from 1.");
        }
        repository.savePolicy(new EscalationPolicyRequest(priority,
                request.enabled(), levels));
    }

    @Transactional
    EscalationInstance start(long incidentId, StartEscalationRequest request, String actor) {
        String incidentStatus = repository.incidentStatus(incidentId);
        if (incidentStatus == null) throw notFound("Incident not found.");
        if (Set.of("RESOLVED", "CLOSED").contains(incidentStatus)) {
            conflict("Cannot escalate a resolved or closed incident.");
        }
        if (repository.activeForIncident(incidentId) != null) {
            conflict("An active escalation already exists for this incident.");
        }
        String priority = normalize(repository.incidentPriority(incidentId));
        EscalationPolicy policy = repository.policy(priority);
        if (policy == null || !policy.enabled()) {
            conflict("No enabled escalation policy exists for this priority.");
        }
        List<EscalationLevel> levels = repository.levels(policy.id());
        if (levels.isEmpty()) conflict("Escalation policy has no levels.");
        return repository.start(incidentId, priority, request.reason(), actor,
                levels.get(0).delayMinutes());
    }

    @Transactional
    EscalationInstance acknowledge(long instanceId, long expectedVersion,
            AcknowledgeEscalationRequest request, String actor) {
        EscalationInstance instance = get(instanceId);
        if (!"ACTIVE".equals(instance.status())) {
            conflict("Only active escalation workflows can be acknowledged.");
        }
        if (repository.acknowledge(instanceId, expectedVersion, actor,
                request.note()) != 1) {
            conflict("Workflow changed concurrently; reload and retry.");
        }
        return get(instanceId);
    }

    EscalationInstance get(long id) {
        EscalationInstance instance = repository.instance(id);
        if (instance == null) throw notFound("Escalation workflow not found.");
        return instance;
    }

    EscalationWorkflowView view(long id) {
        return new EscalationWorkflowView(get(id),
                repository.dispatchEvents(id), repository.history(id));
    }

    List<EscalationInstance> active(int limit) {
        return repository.activeInstances(bounded(limit, 500));
    }

    @Scheduled(fixedDelayString = "${app.incident-escalation.fixed-delay-ms:60000}")
    public void scheduledEvaluation() {
        if (properties.enabled()) evaluate();
    }

    @Transactional
    int evaluate() {
        int advanced = 0;
        for (EscalationInstance instance :
                repository.activeInstances(bounded(properties.batchSize(), 500))) {
            if (instance.nextEscalationAt() == null
                    || instance.nextEscalationAt().isAfter(Instant.now())) continue;
            EscalationPolicy policy = repository.policy(instance.priority());
            if (policy == null || !policy.enabled()) continue;
            List<EscalationLevel> levels = repository.levels(policy.id());
            EscalationLevel next = levels.stream()
                    .filter(level -> level.levelNumber() > instance.currentLevel())
                    .findFirst().orElse(null);
            if (next == null) continue;
            boolean complete = next.levelNumber() == levels.size();
            if (repository.advance(instance.id(), instance.version(), next, complete) != 1) {
                continue;
            }
            repository.createDispatch(instance, next);
            if (complete) {
                repository.history(instance.id(), "WORKFLOW_COMPLETE",
                        next.levelNumber(), "system", "Final escalation level queued.");
            }
            advanced++;
        }
        return advanced;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static int bounded(int value, int max) {
        return Math.max(1, Math.min(value, max));
    }

    private static void badRequest(String message) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static void conflict(String message) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }
}

@RestController
@RequestMapping("/api/recovery-incident-escalations")
class IncidentEscalationController {
    private final IncidentEscalationService service;

    IncidentEscalationController(IncidentEscalationService service) {
        this.service = service;
    }

    @GetMapping("/policies")
    List<EscalationPolicy> policies() {
        return service.policies();
    }

    @GetMapping("/policies/{priority}/levels")
    List<EscalationLevel> levels(@PathVariable String priority) {
        return service.levels(priority);
    }

    @PutMapping("/policies")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void savePolicy(@Valid @RequestBody EscalationPolicyRequest request) {
        service.savePolicy(request);
    }

    @PostMapping("/incidents/{incidentId}/start")
    @ResponseStatus(HttpStatus.CREATED)
    EscalationInstance start(@PathVariable long incidentId,
            @Valid @RequestBody StartEscalationRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.start(incidentId, request, auth.getName());
    }

    @PostMapping("/{id}/acknowledge")
    EscalationInstance acknowledge(@PathVariable long id,
            @RequestParam long expectedVersion,
            @Valid @RequestBody AcknowledgeEscalationRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.acknowledge(id, expectedVersion, request, auth.getName());
    }

    @GetMapping("/{id}")
    EscalationInstance get(@PathVariable long id) {
        return service.get(id);
    }

    @GetMapping("/{id}/history")
    EscalationWorkflowView history(@PathVariable long id) {
        return service.view(id);
    }

    @PostMapping("/evaluate")
    java.util.Map<String, Integer> evaluate() {
        return java.util.Map.of("levelsAdvanced", service.evaluate());
    }

    @GetMapping("/instances")
    List<EscalationInstance> active(@RequestParam(defaultValue = "100") int limit) {
        return service.active(limit);
    }
}

/*
 * PostgreSQL schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_escalation_policies (
 *   id BIGSERIAL PRIMARY KEY,
 *   priority VARCHAR(20) NOT NULL UNIQUE
 *     CHECK (priority IN ('CRITICAL','HIGH','MEDIUM','LOW')),
 *   enabled BOOLEAN NOT NULL DEFAULT TRUE,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_escalation_levels (
 *   id BIGSERIAL PRIMARY KEY,
 *   policy_id BIGINT NOT NULL
 *     REFERENCES sb_recovery_escalation_policies(id) ON DELETE CASCADE,
 *   level_number INTEGER NOT NULL CHECK (level_number BETWEEN 1 AND 8),
 *   delay_minutes INTEGER NOT NULL CHECK (delay_minutes BETWEEN 0 AND 10080),
 *   target_role VARCHAR(60) NOT NULL,
 *   target_username VARCHAR(80),
 *   UNIQUE(policy_id,level_number)
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_escalation_instances (
 *   id BIGSERIAL PRIMARY KEY,
 *   incident_id BIGINT NOT NULL REFERENCES sb_recovery_incidents(id),
 *   priority VARCHAR(20) NOT NULL,
 *   status VARCHAR(20) NOT NULL
 *     CHECK (status IN ('ACTIVE','ACKNOWLEDGED','COMPLETE','CANCELLED')),
 *   current_level INTEGER NOT NULL DEFAULT 0,
 *   started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   next_escalation_at TIMESTAMPTZ,
 *   acknowledged_by VARCHAR(80),
 *   acknowledged_at TIMESTAMPTZ,
 *   completed_at TIMESTAMPTZ,
 *   start_reason VARCHAR(500),
 *   version BIGINT NOT NULL DEFAULT 0
 * );
 *
 * CREATE UNIQUE INDEX IF NOT EXISTS uq_recovery_escalation_active_incident
 *   ON sb_recovery_escalation_instances(incident_id) WHERE status='ACTIVE';
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_escalation_due
 *   ON sb_recovery_escalation_instances(status,next_escalation_at,id);
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_escalation_dispatch_events (
 *   id BIGSERIAL PRIMARY KEY,
 *   instance_id BIGINT NOT NULL
 *     REFERENCES sb_recovery_escalation_instances(id),
 *   incident_id BIGINT NOT NULL REFERENCES sb_recovery_incidents(id),
 *   level_number INTEGER NOT NULL,
 *   target_role VARCHAR(60) NOT NULL,
 *   target_username VARCHAR(80),
 *   status VARCHAR(20) NOT NULL DEFAULT 'PENDING'
 *     CHECK (status IN ('PENDING','CLAIMED','SENT','FAILED')),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   UNIQUE(instance_id,level_number)
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_escalation_history (
 *   id BIGSERIAL PRIMARY KEY,
 *   instance_id BIGINT NOT NULL
 *     REFERENCES sb_recovery_escalation_instances(id),
 *   event_type VARCHAR(50) NOT NULL,
 *   level_number INTEGER NOT NULL DEFAULT 0,
 *   actor_username VARCHAR(80) NOT NULL,
 *   details VARCHAR(1000) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_escalation_history_instance
 *   ON sb_recovery_escalation_history(instance_id,created_at,id);
 *
 * Sample policy:
 * PUT /api/recovery-incident-escalations/policies
 * {
 *   "priority": "CRITICAL",
 *   "enabled": true,
 *   "levels": [
 *     {"levelNumber":1,"delayMinutes":0,"targetRole":"ON_CALL","targetUsername":"operator1"},
 *     {"levelNumber":2,"delayMinutes":15,"targetRole":"TEAM_LEAD","targetUsername":"lead1"},
 *     {"levelNumber":3,"delayMinutes":30,"targetRole":"INCIDENT_MANAGER","targetUsername":"manager1"}
 *   ]
 * }
 *
 * Notes / limitations:
 * - The first level is queued by the evaluator when its delay is due; with
 *   delayMinutes=0 it is eligible on the next scheduler run.
 * - One escalation level is advanced per evaluation pass to avoid skipping
 *   intermediate notifications. A delayed workflow therefore catches up over
 *   multiple scheduler cycles.
 * - A workflow marked COMPLETE means all levels were queued, not that a human
 *   acknowledged or an external message was delivered.
 * - Dispatch events are a durable outbox, but a separate consumer must claim,
 *   deliver, retry and mark them SENT/FAILED. Use SELECT FOR UPDATE SKIP LOCKED
 *   in a multi-instance deployment.
 * - Policy edits replace configured levels. Avoid editing a policy while
 *   active workflows depend on it; production should snapshot levels per
 *   workflow or version policies.
 * - Add role-based authorization, verified target identities, cancellation,
 *   incident-resolution auto-stop, business-hour calendars, and tests before
 *   production use.
 */
