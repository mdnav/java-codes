/*
 * Program 222: Spring Boot PostgreSQL Recovery Drill Orchestrator
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * This program implements a SAFE recovery-drill control plane. It provisions
 * no database, executes no pg_restore/pg_basebackup/pg_ctl commands, and never
 * connects to a production target. Instead, it:
 *   - registers explicitly approved isolated drill targets;
 *   - creates an auditable drill request tied to a completed backup;
 *   - enforces target-environment and approval checks;
 *   - records operator-reported restore start/end and verification results;
 *   - calculates measured restore duration and records a final report.
 *
 * A real executor should be a separate, tightly sandboxed worker with
 * allow-listed hosts, credentials, network policy, resource limits, and
 * explicit target isolation. Never accept arbitrary shell commands or
 * arbitrary JDBC URLs from an HTTP request.
 *
 * APIs (HTTP Basic authentication):
 *   GET  /api/recovery-drills/targets
 *   POST /api/recovery-drills
 *   GET  /api/recovery-drills
 *   GET  /api/recovery-drills/{id}
 *   POST /api/recovery-drills/{id}/approve
 *   POST /api/recovery-drills/{id}/start
 *   POST /api/recovery-drills/{id}/complete
 *   POST /api/recovery-drills/{id}/verify
 *   GET  /api/recovery-drills/{id}/report
 *
 * Uses existing sb_users and sb_pitr_base_backups tables.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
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
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@SpringBootApplication
public class JDBCFunctionSpringBootAutomatedRecoveryDrillDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootAutomatedRecoveryDrillDemo.class, args);
    }
}

@Configuration
class RecoveryDrillSecurityConfiguration {
    @Bean
    UserDetailsService recoveryDrillUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_DRILL_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryDrillSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-drills/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record DrillTarget(long id, String targetName, String environment,
                   String endpointAlias, boolean isolated, boolean enabled) {}

record CreateDrillRequest(
        @NotNull Long backupId,
        @NotNull Long targetId,
        @NotBlank @Size(max = 500) String purpose) {}

record DrillActionRequest(@NotBlank @Size(max = 1000) String details) {}

record DrillVerificationRequest(
        @NotNull Boolean dataIntegrityPassed,
        @NotNull Boolean applicationSmokeTestPassed,
        @NotBlank @Size(max = 1500) String verificationNotes) {}

record RecoveryDrillView(
        long id, long backupId, String backupName, long targetId,
        String targetName, String status, String purpose,
        String requestedBy, String approvedBy, Instant approvedAt,
        Instant startedAt, Instant completedAt, Long durationSeconds,
        Boolean dataIntegrityPassed, Boolean applicationSmokeTestPassed,
        String verificationNotes, String finalReport,
        Instant createdAt) {}

record DrillAuditEvent(long id, long drillId, String eventType,
                       String actor, String details, Instant createdAt) {}

@Repository
class RecoveryDrillRepository {
    private final JdbcTemplate jdbc;

    RecoveryDrillRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<DrillTarget> targets() {
        return jdbc.query("""
                SELECT id,target_name,environment,endpoint_alias,isolated,enabled
                FROM sb_recovery_drill_targets
                WHERE enabled=true ORDER BY target_name
                """, (rs, row) -> new DrillTarget(
                rs.getLong("id"), rs.getString("target_name"),
                rs.getString("environment"), rs.getString("endpoint_alias"),
                rs.getBoolean("isolated"), rs.getBoolean("enabled")));
    }

    DrillTarget target(long id) {
        List<DrillTarget> rows = jdbc.query("""
                SELECT id,target_name,environment,endpoint_alias,isolated,enabled
                FROM sb_recovery_drill_targets WHERE id=?
                """, (rs, row) -> new DrillTarget(
                rs.getLong("id"), rs.getString("target_name"),
                rs.getString("environment"), rs.getString("endpoint_alias"),
                rs.getBoolean("isolated"), rs.getBoolean("enabled")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    BackupInfo backup(long id) {
        List<BackupInfo> rows = jdbc.query("""
                SELECT id,backup_name,status FROM sb_pitr_base_backups
                WHERE id=? AND status='COMPLETED'
                """, (rs, row) -> new BackupInfo(
                rs.getLong("id"), rs.getString("backup_name"),
                rs.getString("status")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    long create(BackupInfo backup, DrillTarget target, String purpose, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_drills
                  (backup_id,backup_name,target_id,target_name,status,purpose,requested_by)
                VALUES (?,?,?,?,'PENDING_APPROVAL',?,?,?) RETURNING id
                """, Long.class, backup.id(), backup.name(), target.id(),
                target.targetName(), purpose, actor);
        if (id == null) throw new IllegalStateException("Could not create drill.");
        audit(id, "DRILL_REQUESTED", actor, "Recovery drill request created.");
        return id;
    }

    @Transactional
    void approve(long id, String actor, String details) {
        int changed = jdbc.update("""
                UPDATE sb_recovery_drills
                SET status='APPROVED',approved_by=?,approved_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='PENDING_APPROVAL'
                """, actor, id);
        requireOne(changed, "Drill is not awaiting approval.");
        audit(id, "DRILL_APPROVED", actor, details);
    }

    @Transactional
    void start(long id, String actor, String details) {
        int changed = jdbc.update("""
                UPDATE sb_recovery_drills
                SET status='RUNNING',started_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='APPROVED'
                """, id);
        requireOne(changed, "Only an approved drill can be started.");
        audit(id, "DRILL_STARTED", actor, details);
    }

    @Transactional
    void complete(long id, String actor, String details) {
        int changed = jdbc.update("""
                UPDATE sb_recovery_drills
                SET status='RESTORE_COMPLETED',completed_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='RUNNING'
                """, id);
        requireOne(changed, "Only a running drill can be completed.");
        audit(id, "RESTORE_COMPLETED", actor, details);
    }

    @Transactional
    void verify(long id, String actor, boolean dataPassed,
                boolean smokePassed, String notes, long durationSeconds) {
        String status = dataPassed && smokePassed ? "PASSED" : "FAILED";
        String report = "Restore duration: " + durationSeconds
                + " seconds. Data integrity: " + dataPassed
                + ". Application smoke test: " + smokePassed
                + ". Overall result: " + status
                + ". Notes: " + notes;
        int changed = jdbc.update("""
                UPDATE sb_recovery_drills
                SET status=?,data_integrity_passed=?,
                    application_smoke_test_passed=?,verification_notes=?,
                    duration_seconds=?,final_report=?
                WHERE id=? AND status='RESTORE_COMPLETED'
                """, status, dataPassed, smokePassed, notes,
                durationSeconds, report, id);
        requireOne(changed, "Restore must be completed before verification.");
        audit(id, "DRILL_VERIFIED", actor, report);
    }

    RecoveryDrillView drill(long id) {
        List<RecoveryDrillView> rows = jdbc.query("""
                SELECT * FROM sb_recovery_drills WHERE id=?
                """, (rs, row) -> mapDrill(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<RecoveryDrillView> drills(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_drills
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapDrill(rs), limit);
    }

    List<DrillAuditEvent> audit(long id) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_drill_audit
                WHERE drill_id=? ORDER BY created_at,id
                """, (rs, row) -> new DrillAuditEvent(
                rs.getLong("id"), rs.getLong("drill_id"),
                rs.getString("event_type"), rs.getString("actor"),
                rs.getString("details"), instant(rs.getTimestamp("created_at"))), id);
    }

    private void audit(long id, String type, String actor, String details) {
        jdbc.update("""
                INSERT INTO sb_recovery_drill_audit(drill_id,event_type,actor,details)
                VALUES (?,?,?,?)
                """, id, type, actor, details);
    }

    private void requireOne(int changed, String message) {
        if (changed != 1) throw new IllegalStateException(message);
    }

    private RecoveryDrillView mapDrill(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        Timestamp started = rs.getTimestamp("started_at");
        Timestamp completed = rs.getTimestamp("completed_at");
        Long duration = (Long) rs.getObject("duration_seconds");
        return new RecoveryDrillView(
                rs.getLong("id"), rs.getLong("backup_id"),
                rs.getString("backup_name"), rs.getLong("target_id"),
                rs.getString("target_name"), rs.getString("status"),
                rs.getString("purpose"), rs.getString("requested_by"),
                rs.getString("approved_by"), instant(rs.getTimestamp("approved_at")),
                instant(started), instant(completed), duration,
                (Boolean) rs.getObject("data_integrity_passed"),
                (Boolean) rs.getObject("application_smoke_test_passed"),
                rs.getString("verification_notes"), rs.getString("final_report"),
                instant(rs.getTimestamp("created_at")));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    record BackupInfo(long id, String name, String status) {}
}

@Service
class RecoveryDrillService {
    private static final Pattern SAFE_PURPOSE =
            Pattern.compile("[\\p{L}\\p{N} .,_():;/-]{1,500}");
    private final RecoveryDrillRepository repository;

    RecoveryDrillService(RecoveryDrillRepository repository) {
        this.repository = repository;
    }

    List<DrillTarget> targets() {
        return repository.targets();
    }

    RecoveryDrillView create(CreateDrillRequest request, String actor) {
        var backup = repository.backup(request.backupId());
        if (backup == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Completed base backup not found.");
        DrillTarget target = repository.target(request.targetId());
        if (target == null || !target.enabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Enabled drill target not found.");
        }
        if (!target.isolated()
                || !"DRILL".equalsIgnoreCase(target.environment())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Target must be explicitly marked isolated and use DRILL environment.");
        }
        String purpose = request.purpose().trim();
        if (!SAFE_PURPOSE.matcher(purpose).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Purpose contains unsupported characters or is too long.");
        }
        long id = repository.create(backup, target, purpose, actor);
        return get(id);
    }

    RecoveryDrillView approve(long id, String actor, String details) {
        get(id);
        repository.approve(id, actor, clean(details));
        return get(id);
    }

    RecoveryDrillView start(long id, String actor, String details) {
        RecoveryDrillView drill = get(id);
        DrillTarget target = repository.target(drill.targetId());
        if (target == null || !target.enabled() || !target.isolated()
                || !"DRILL".equalsIgnoreCase(target.environment())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Target isolation check failed; drill cannot start.");
        }
        repository.start(id, actor, clean(details));
        return get(id);
    }

    RecoveryDrillView complete(long id, String actor, String details) {
        get(id);
        repository.complete(id, actor, clean(details));
        return get(id);
    }

    RecoveryDrillView verify(long id, String actor, DrillVerificationRequest request) {
        RecoveryDrillView drill = get(id);
        if (drill.startedAt() == null || drill.completedAt() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Drill has no completed restore interval.");
        }
        long seconds = Duration.between(
                drill.startedAt(), drill.completedAt()).getSeconds();
        if (seconds < 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Restore completion timestamp precedes start timestamp.");
        }
        repository.verify(id, actor, request.dataIntegrityPassed(),
                request.applicationSmokeTestPassed(),
                clean(request.verificationNotes()), seconds);
        return get(id);
    }

    RecoveryDrillView get(long id) {
        RecoveryDrillView drill = repository.drill(id);
        if (drill == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Recovery drill not found.");
        return drill;
    }

    List<RecoveryDrillView> drills(int limit) {
        return repository.drills(Math.max(1, Math.min(limit, 100)));
    }

    List<DrillAuditEvent> audit(long id) {
        get(id);
        return repository.audit(id);
    }

    private String clean(String value) {
        if (value == null) return "";
        String cleaned = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return cleaned.substring(0, Math.min(cleaned.length(), 1000));
    }
}

@RestController
@RequestMapping("/api/recovery-drills")
class RecoveryDrillController {
    private final RecoveryDrillService service;

    RecoveryDrillController(RecoveryDrillService service) {
        this.service = service;
    }

    @GetMapping("/targets")
    List<DrillTarget> targets() {
        return service.targets();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    RecoveryDrillView create(@Valid @RequestBody CreateDrillRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.create(request, auth.getName());
    }

    @GetMapping
    List<RecoveryDrillView> drills(@RequestParam(defaultValue = "25") int limit) {
        return service.drills(limit);
    }

    @GetMapping("/{id}")
    RecoveryDrillView get(@PathVariable long id) {
        return service.get(id);
    }

    @PostMapping("/{id}/approve")
    RecoveryDrillView approve(@PathVariable long id,
            @Valid @RequestBody DrillActionRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.approve(id, auth.getName(), request.details());
    }

    @PostMapping("/{id}/start")
    RecoveryDrillView start(@PathVariable long id,
            @Valid @RequestBody DrillActionRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.start(id, auth.getName(), request.details());
    }

    @PostMapping("/{id}/complete")
    RecoveryDrillView complete(@PathVariable long id,
            @Valid @RequestBody DrillActionRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.complete(id, auth.getName(), request.details());
    }

    @PostMapping("/{id}/verify")
    RecoveryDrillView verify(@PathVariable long id,
            @Valid @RequestBody DrillVerificationRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.verify(id, auth.getName(), request);
    }

    @GetMapping("/{id}/report")
    RecoveryDrillReport report(@PathVariable long id) {
        return new RecoveryDrillReport(service.get(id), service.audit(id));
    }

    record RecoveryDrillReport(RecoveryDrillView drill,
                               List<DrillAuditEvent> auditTrail) {}
}

/*
 * Schema additions:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_drill_targets (
 *   id BIGSERIAL PRIMARY KEY,
 *   target_name VARCHAR(120) NOT NULL UNIQUE,
 *   environment VARCHAR(20) NOT NULL,
 *   endpoint_alias VARCHAR(120) NOT NULL,
 *   isolated BOOLEAN NOT NULL DEFAULT FALSE,
 *   enabled BOOLEAN NOT NULL DEFAULT TRUE,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   CHECK (environment IN ('DRILL','PRODUCTION','STAGING'))
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_drills (
 *   id BIGSERIAL PRIMARY KEY,
 *   backup_id BIGINT NOT NULL REFERENCES sb_pitr_base_backups(id),
 *   backup_name VARCHAR(255) NOT NULL,
 *   target_id BIGINT NOT NULL REFERENCES sb_recovery_drill_targets(id),
 *   target_name VARCHAR(120) NOT NULL,
 *   status VARCHAR(24) NOT NULL CHECK (status IN
 *     ('PENDING_APPROVAL','APPROVED','RUNNING','RESTORE_COMPLETED','PASSED','FAILED')),
 *   purpose VARCHAR(500) NOT NULL,
 *   requested_by VARCHAR(80) NOT NULL,
 *   approved_by VARCHAR(80),
 *   approved_at TIMESTAMPTZ,
 *   started_at TIMESTAMPTZ,
 *   completed_at TIMESTAMPTZ,
 *   duration_seconds BIGINT,
 *   data_integrity_passed BOOLEAN,
 *   application_smoke_test_passed BOOLEAN,
 *   verification_notes VARCHAR(1500),
 *   final_report VARCHAR(2000),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_drill_audit (
 *   id BIGSERIAL PRIMARY KEY,
 *   drill_id BIGINT NOT NULL REFERENCES sb_recovery_drills(id) ON DELETE CASCADE,
 *   event_type VARCHAR(40) NOT NULL,
 *   actor VARCHAR(80) NOT NULL,
 *   details VARCHAR(1000) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * Example isolated target registration:
 * INSERT INTO sb_recovery_drill_targets
 *   (target_name,environment,endpoint_alias,isolated,enabled)
 * VALUES ('recovery-lab-01','DRILL','RECOVERY_LAB_01',true,true);
 *
 * Workflow:
 * 1. Apply schema; ensure sb_pitr_base_backups and sb_users exist.
 * 2. Register an isolated target. endpoint_alias is descriptive only; this
 *    demo does not connect to it or execute restore commands.
 * 3. Create a drill request using a completed backup and target ID.
 * 4. A separate authorized operator approves the request.
 * 5. Operator starts and completes the actual restore in an independently
 *    secured recovery environment, then records those events through the API.
 * 6. Submit data-integrity and application smoke-test results.
 * 7. Retrieve /api/recovery-drills/{id}/report for the audit trail.
 *
 * Production requirements:
 * - Enforce separation of requester and approver identities in authorization.
 * - Add approval policy, target leases, concurrency locks and immutable audit.
 * - Use a dedicated restore worker and credentials scoped only to isolated labs.
 * - Verify row counts, checksums, application invariants and service startup.
 * - Record RPO/RTO targets and compare measured results with objectives.
 * - Do not treat operator-entered verification flags as independent proof.
 */
