/*
 * Program 237: Spring Boot PostgreSQL Backup Recovery Incident Management System
 *
 * Java 17+, Spring Boot 3.x dependencies:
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
 * APIs (HTTP Basic authentication):
 *   POST  /api/recovery-incidents
 *   GET   /api/recovery-incidents?status=OPEN&limit=50
 *   GET   /api/recovery-incidents/{id}
 *   PATCH /api/recovery-incidents/{id}/assignment
 *   PATCH /api/recovery-incidents/{id}/status
 *   POST  /api/recovery-incidents/{id}/actions
 *   GET   /api/recovery-incidents/{id}/actions
 *   GET   /api/recovery-incidents/{id}/audit
 *
 * Existing tables expected:
 *   sb_users(username,password_hash)
 *   sb_recovery_compliance_alerts(id,severity,description,status,created_at)
 *
 * New incident, action and audit tables are defined at the bottom.
 *
 * Design:
 *   - One incident per source alert (unique source_alert_id).
 *   - Incident state transitions are validated in service logic.
 *   - Every assignment, status change, and corrective-action change is audited.
 *   - SQL updates use optimistic version checks to detect concurrent edits.
 *   - This application records incidents; it does not alter source alert status.
 *
 * Production note:
 *   Authentication is included, but this sample does not implement fine-grained
 *   authorization or per-team tenant isolation. Add those before production.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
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
public class JDBCFunctionSpringBootBackupRecoveryIncidentManagementSystemDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryIncidentManagementSystemDemo.class,
                args);
    }
}

@Configuration
class RecoveryIncidentSecurityConfiguration {
    @Bean
    UserDetailsService recoveryIncidentUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_INCIDENT_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryIncidentSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-incidents/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record CreateRecoveryIncidentRequest(
        long sourceAlertId,
        @NotBlank @Size(max = 20) String priority,
        @NotBlank @Size(max = 200) String title,
        @NotBlank @Size(max = 4000) String description,
        @Size(max = 80) String ownerUsername) {}

record AssignmentRequest(@Size(max = 80) String ownerUsername,
                         long expectedVersion) {}

record IncidentStatusRequest(@NotBlank String status,
                             @Size(max = 2000) String resolutionSummary,
                             long expectedVersion) {}

record CorrectiveActionRequest(
        @NotBlank @Size(max = 2000) String description,
        @Size(max = 80) String ownerUsername,
        @NotBlank @Size(max = 20) String status) {}

record UpdateCorrectiveActionRequest(
        @NotBlank @Size(max = 2000) String description,
        @Size(max = 80) String ownerUsername,
        @NotBlank @Size(max = 20) String status,
        long expectedVersion) {}

record RecoveryIncident(long id, long sourceAlertId, String priority,
        String title, String description, String status, String ownerUsername,
        String resolutionSummary, long version, Instant createdAt,
        Instant updatedAt, Instant resolvedAt) {}

record CorrectiveAction(long id, long incidentId, String description,
        String ownerUsername, String status, long version,
        Instant createdAt, Instant updatedAt) {}

record IncidentAuditEntry(long id, long incidentId, String actorUsername,
        String eventType, String details, Instant createdAt) {}

@Repository
class RecoveryIncidentRepository {
    private final JdbcTemplate jdbc;

    RecoveryIncidentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    boolean sourceAlertExists(long alertId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sb_recovery_compliance_alerts WHERE id=?",
                Integer.class, alertId);
        return count != null && count > 0;
    }

    RecoveryIncident create(long alertId, String priority, String title,
            String description, String owner, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_incidents
                  (source_alert_id,priority,title,description,status,owner_username,
                   created_by,created_at,updated_at,version)
                VALUES (?,?,?,?,'OPEN',?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                RETURNING id
                """, Long.class, alertId, priority, title, description,
                owner, actor);
        if (id == null) throw new IllegalStateException("Incident insert returned no ID.");
        audit(id, actor, "INCIDENT_CREATED",
                "Incident created from source alert " + alertId + ".");
        return find(id);
    }

    RecoveryIncident find(long id) {
        List<RecoveryIncident> rows = jdbc.query("""
                SELECT id,source_alert_id,priority,title,description,status,
                       owner_username,resolution_summary,version,created_at,
                       updated_at,resolved_at
                FROM sb_recovery_incidents WHERE id=?
                """, (rs, row) -> mapIncident(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<RecoveryIncident> list(String status, int limit) {
        if (status == null || status.isBlank()) {
            return jdbc.query("""
                    SELECT id,source_alert_id,priority,title,description,status,
                           owner_username,resolution_summary,version,created_at,
                           updated_at,resolved_at
                    FROM sb_recovery_incidents
                    ORDER BY updated_at DESC,id DESC LIMIT ?
                    """, (rs, row) -> mapIncident(rs), limit);
        }
        return jdbc.query("""
                SELECT id,source_alert_id,priority,title,description,status,
                       owner_username,resolution_summary,version,created_at,
                       updated_at,resolved_at
                FROM sb_recovery_incidents
                WHERE status=? ORDER BY updated_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapIncident(rs), status, limit);
    }

    void assign(long id, String owner, long expectedVersion, String actor) {
        int changed = jdbc.update("""
                UPDATE sb_recovery_incidents
                SET owner_username=?,updated_at=CURRENT_TIMESTAMP,version=version+1
                WHERE id=? AND version=? AND status NOT IN ('RESOLVED','CLOSED')
                """, owner, id, expectedVersion);
        if (changed != 1) throw new OptimisticLockFailure();
        audit(id, actor, "ASSIGNED", "Owner changed to " + safe(owner) + ".");
    }

    void changeStatus(long id, String status, String resolution,
            long expectedVersion, String actor) {
        int changed = jdbc.update("""
                UPDATE sb_recovery_incidents
                SET status=?,resolution_summary=?,updated_at=CURRENT_TIMESTAMP,
                    resolved_at=CASE WHEN ?='RESOLVED' THEN CURRENT_TIMESTAMP
                                     ELSE resolved_at END,
                    version=version+1
                WHERE id=? AND version=?
                """, status, resolution, status, id, expectedVersion);
        if (changed != 1) throw new OptimisticLockFailure();
        audit(id, actor, "STATUS_CHANGED", "Status changed to " + status + ".");
    }

    CorrectiveAction createAction(long incidentId, String description,
            String owner, String status, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_corrective_actions
                  (incident_id,description,owner_username,status,version,
                   created_at,updated_at)
                VALUES (?,?,?,?,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                RETURNING id
                """, Long.class, incidentId, description, owner, status);
        if (id == null) throw new IllegalStateException("Action insert returned no ID.");
        audit(incidentId, actor, "CORRECTIVE_ACTION_CREATED",
                "Corrective action " + id + " created.");
        return action(id);
    }

    CorrectiveAction updateAction(long actionId, long incidentId,
            UpdateCorrectiveActionRequest request, String actor) {
        int changed = jdbc.update("""
                UPDATE sb_recovery_corrective_actions
                SET description=?,owner_username=?,status=?,
                    updated_at=CURRENT_TIMESTAMP,version=version+1
                WHERE id=? AND incident_id=? AND version=?
                """, request.description(), request.ownerUsername(),
                request.status(), actionId, incidentId, request.expectedVersion());
        if (changed != 1) throw new OptimisticLockFailure();
        audit(incidentId, actor, "CORRECTIVE_ACTION_UPDATED",
                "Corrective action " + actionId + " updated to " + request.status() + ".");
        return action(actionId);
    }

    CorrectiveAction action(long id) {
        List<CorrectiveAction> rows = jdbc.query("""
                SELECT id,incident_id,description,owner_username,status,version,
                       created_at,updated_at
                FROM sb_recovery_corrective_actions WHERE id=?
                """, (rs, row) -> mapAction(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<CorrectiveAction> actions(long incidentId) {
        return jdbc.query("""
                SELECT id,incident_id,description,owner_username,status,version,
                       created_at,updated_at
                FROM sb_recovery_corrective_actions
                WHERE incident_id=? ORDER BY created_at,id
                """, (rs, row) -> mapAction(rs), incidentId);
    }

    void audit(long incidentId, String actor, String type, String details) {
        jdbc.update("""
                INSERT INTO sb_recovery_incident_audit
                  (incident_id,actor_username,event_type,details,created_at)
                VALUES (?,?,?,?,CURRENT_TIMESTAMP)
                """, incidentId, actor, type, details);
    }

    List<IncidentAuditEntry> auditEntries(long incidentId) {
        return jdbc.query("""
                SELECT id,incident_id,actor_username,event_type,details,created_at
                FROM sb_recovery_incident_audit
                WHERE incident_id=? ORDER BY created_at,id
                """, (rs, row) -> new IncidentAuditEntry(rs.getLong("id"),
                rs.getLong("incident_id"), rs.getString("actor_username"),
                rs.getString("event_type"), rs.getString("details"),
                rs.getTimestamp("created_at").toInstant()), incidentId);
    }

    private static RecoveryIncident mapIncident(ResultSet rs) throws SQLException {
        return new RecoveryIncident(rs.getLong("id"), rs.getLong("source_alert_id"),
                rs.getString("priority"), rs.getString("title"),
                rs.getString("description"), rs.getString("status"),
                rs.getString("owner_username"), rs.getString("resolution_summary"),
                rs.getLong("version"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                instant(rs.getTimestamp("resolved_at")));
    }

    private static CorrectiveAction mapAction(ResultSet rs) throws SQLException {
        return new CorrectiveAction(rs.getLong("id"), rs.getLong("incident_id"),
                rs.getString("description"), rs.getString("owner_username"),
                rs.getString("status"), rs.getLong("version"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static String safe(String value) {
        return value == null ? "unassigned" : value.replaceAll("[\\r\\n]", "");
    }
}

class OptimisticLockFailure extends RuntimeException {
    OptimisticLockFailure() {
        super("The record was changed by another request. Reload and retry.");
    }
}

@Service
class RecoveryIncidentService {
    private static final Set<String> PRIORITIES =
            Set.of("CRITICAL", "HIGH", "MEDIUM", "LOW");
    private static final Set<String> STATUSES =
            Set.of("OPEN", "IN_PROGRESS", "RESOLVED", "CLOSED");
    private static final Set<String> ACTION_STATUSES =
            Set.of("OPEN", "IN_PROGRESS", "COMPLETED", "CANCELLED");

    private final RecoveryIncidentRepository repository;

    RecoveryIncidentService(RecoveryIncidentRepository repository) {
        this.repository = repository;
    }

    @Transactional
    RecoveryIncident create(CreateRecoveryIncidentRequest request, String actor) {
        if (!repository.sourceAlertExists(request.sourceAlertId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Source compliance alert not found.");
        }
        String priority = upper(request.priority());
        if (!PRIORITIES.contains(priority)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported priority.");
        }
        try {
            return repository.create(request.sourceAlertId(), priority,
                    request.title().trim(), request.description().trim(),
                    blankToNull(request.ownerUsername()), actor);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "An incident already exists for this source alert.");
        }
    }

    RecoveryIncident get(long id) {
        RecoveryIncident incident = repository.find(id);
        if (incident == null) throw notFound();
        return incident;
    }

    List<RecoveryIncident> list(String status, int limit) {
        String normalized = status == null || status.isBlank() ? null : upper(status);
        if (normalized != null && !STATUSES.contains(normalized)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported incident status.");
        }
        return repository.list(normalized, bounded(limit, 200));
    }

    @Transactional
    RecoveryIncident assign(long id, AssignmentRequest request, String actor) {
        RecoveryIncident current = get(id);
        try {
            repository.assign(id, blankToNull(request.ownerUsername()),
                    request.expectedVersion(), actor);
        } catch (OptimisticLockFailure e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
        return get(id);
    }

    @Transactional
    RecoveryIncident changeStatus(long id, IncidentStatusRequest request, String actor) {
        RecoveryIncident current = get(id);
        String next = upper(request.status());
        if (!STATUSES.contains(next)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported incident status.");
        }
        if (!allowedTransition(current.status(), next)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Invalid incident status transition.");
        }
        if ("RESOLVED".equals(next) && (request.resolutionSummary() == null
                || request.resolutionSummary().isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A resolution summary is required.");
        }
        try {
            repository.changeStatus(id, next, request.resolutionSummary(),
                    request.expectedVersion(), actor);
        } catch (OptimisticLockFailure e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
        return get(id);
    }

    @Transactional
    CorrectiveAction createAction(long incidentId, CorrectiveActionRequest request,
            String actor) {
        RecoveryIncident incident = get(incidentId);
        if (Set.of("RESOLVED", "CLOSED").contains(incident.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Cannot add actions to a resolved or closed incident.");
        }
        String status = upper(request.status());
        if (!ACTION_STATUSES.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported corrective-action status.");
        }
        return repository.createAction(incidentId, request.description().trim(),
                blankToNull(request.ownerUsername()), status, actor);
    }

    @Transactional
    CorrectiveAction updateAction(long incidentId, long actionId,
            UpdateCorrectiveActionRequest request, String actor) {
        get(incidentId);
        String status = upper(request.status());
        if (!ACTION_STATUSES.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported corrective-action status.");
        }
        try {
            CorrectiveAction action = repository.updateAction(actionId, incidentId,
                    new UpdateCorrectiveActionRequest(request.description().trim(),
                            blankToNull(request.ownerUsername()), status,
                            request.expectedVersion()), actor);
            return action;
        } catch (OptimisticLockFailure e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    List<CorrectiveAction> actions(long incidentId) {
        get(incidentId);
        return repository.actions(incidentId);
    }

    List<IncidentAuditEntry> audit(long incidentId) {
        get(incidentId);
        return repository.auditEntries(incidentId);
    }

    private static boolean allowedTransition(String current, String next) {
        return switch (current) {
            case "OPEN" -> Set.of("IN_PROGRESS", "RESOLVED", "CLOSED").contains(next);
            case "IN_PROGRESS" -> Set.of("OPEN", "RESOLVED", "CLOSED").contains(next);
            case "RESOLVED" -> Set.of("IN_PROGRESS", "CLOSED").contains(next);
            case "CLOSED" -> false;
            default -> false;
        };
    }

    private static String upper(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static int bounded(int value, int max) {
        return Math.max(1, Math.min(value, max));
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Incident not found.");
    }
}

@RestController
@RequestMapping("/api/recovery-incidents")
class RecoveryIncidentController {
    private final RecoveryIncidentService service;

    RecoveryIncidentController(RecoveryIncidentService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    RecoveryIncident create(@Valid @RequestBody CreateRecoveryIncidentRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.create(request, auth.getName());
    }

    @GetMapping
    List<RecoveryIncident> list(@RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit) {
        return service.list(status, limit);
    }

    @GetMapping("/{id}")
    RecoveryIncident get(@PathVariable long id) {
        return service.get(id);
    }

    @PatchMapping("/{id}/assignment")
    RecoveryIncident assign(@PathVariable long id,
            @Valid @RequestBody AssignmentRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.assign(id, request, auth.getName());
    }

    @PatchMapping("/{id}/status")
    RecoveryIncident changeStatus(@PathVariable long id,
            @Valid @RequestBody IncidentStatusRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.changeStatus(id, request, auth.getName());
    }

    @PostMapping("/{id}/actions")
    @ResponseStatus(HttpStatus.CREATED)
    CorrectiveAction createAction(@PathVariable long id,
            @Valid @RequestBody CorrectiveActionRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.createAction(id, request, auth.getName());
    }

    @PatchMapping("/{id}/actions/{actionId}")
    CorrectiveAction updateAction(@PathVariable long id, @PathVariable long actionId,
            @Valid @RequestBody UpdateCorrectiveActionRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.updateAction(id, actionId, request, auth.getName());
    }

    @GetMapping("/{id}/actions")
    List<CorrectiveAction> actions(@PathVariable long id) {
        return service.actions(id);
    }

    @GetMapping("/{id}/audit")
    List<IncidentAuditEntry> audit(@PathVariable long id) {
        return service.audit(id);
    }
}

/*
 * PostgreSQL schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_incidents (
 *   id BIGSERIAL PRIMARY KEY,
 *   source_alert_id BIGINT NOT NULL UNIQUE
 *     REFERENCES sb_recovery_compliance_alerts(id),
 *   priority VARCHAR(20) NOT NULL
 *     CHECK (priority IN ('CRITICAL','HIGH','MEDIUM','LOW')),
 *   title VARCHAR(200) NOT NULL,
 *   description VARCHAR(4000) NOT NULL,
 *   status VARCHAR(20) NOT NULL DEFAULT 'OPEN'
 *     CHECK (status IN ('OPEN','IN_PROGRESS','RESOLVED','CLOSED')),
 *   owner_username VARCHAR(80),
 *   resolution_summary VARCHAR(2000),
 *   created_by VARCHAR(80) NOT NULL,
 *   version BIGINT NOT NULL DEFAULT 0,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   resolved_at TIMESTAMPTZ
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_incidents_status_updated
 *   ON sb_recovery_incidents(status,updated_at DESC);
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_corrective_actions (
 *   id BIGSERIAL PRIMARY KEY,
 *   incident_id BIGINT NOT NULL REFERENCES sb_recovery_incidents(id),
 *   description VARCHAR(2000) NOT NULL,
 *   owner_username VARCHAR(80),
 *   status VARCHAR(20) NOT NULL DEFAULT 'OPEN'
 *     CHECK (status IN ('OPEN','IN_PROGRESS','COMPLETED','CANCELLED')),
 *   version BIGINT NOT NULL DEFAULT 0,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_corrective_actions_incident
 *   ON sb_recovery_corrective_actions(incident_id,created_at);
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_incident_audit (
 *   id BIGSERIAL PRIMARY KEY,
 *   incident_id BIGINT NOT NULL REFERENCES sb_recovery_incidents(id),
 *   actor_username VARCHAR(80) NOT NULL,
 *   event_type VARCHAR(50) NOT NULL,
 *   details VARCHAR(2000) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_incident_audit_incident
 *   ON sb_recovery_incident_audit(incident_id,created_at,id);
 *
 * Example create request:
 * {
 *   "sourceAlertId": 42,
 *   "priority": "CRITICAL",
 *   "title": "Backup verification failed",
 *   "description": "The latest recovery verification did not complete.",
 *   "ownerUsername": "operator1"
 * }
 *
 * Implementation notes:
 * - Source alert table names/columns must be checked against the installed
 *   Program 232 schema before applying.
 * - Corrective-action changes are version-checked. Incident assignment and
 *   status updates require the caller to send the current version.
 * - The audit table is append-only through this API, but database administrators
 *   can still modify it; production deployments should restrict direct writes.
 * - This sample uses one incident per source alert. For repeated occurrences,
 *   use a separate incident-occurrence table or allow multiple incidents.
 * - Add fine-grained roles, user existence checks for owners, pagination
 *   cursors, audit immutability controls and integration tests before production.
 */
