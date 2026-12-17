/*
 * Program 218: Spring Boot PostgreSQL Point-in-Time Recovery (PITR) Planner
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * Properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   backup.pitr.base-backup-directory=${BASE_BACKUP_DIRECTORY}
 *   backup.pitr.wal-archive-directory=${WAL_ARCHIVE_DIRECTORY}
 *
 * This is a PITR planning and preflight-validation service. It DOES NOT run
 * pg_ctl, start PostgreSQL, overwrite a data directory, or perform recovery.
 * It checks a registered base-backup directory and WAL archive coverage
 * manifest, then creates an auditable recovery plan for an operator.
 *
 * Expected manifest format: one WAL segment filename per line, for example:
 *   00000001000000000000000A
 *   00000001000000000000000B
 *
 * The manifest is an inventory supplied by the backup/archive process. A
 * manifest entry is not cryptographic proof that a WAL segment is intact.
 * Production systems should verify checksums, archive_command logs, timeline
 * history files, backup_label, and PostgreSQL version compatibility.
 *
 * Endpoints (HTTP Basic authentication):
 *   GET  /api/pitr/base-backups
 *   POST /api/pitr/plans
 *   GET  /api/pitr/plans
 *   GET  /api/pitr/plans/{id}
 *   POST /api/pitr/plans/{id}/validate
 *
 * Schema additions are documented at the bottom of this source file.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@SpringBootApplication
public class JDBCFunctionSpringBootPointInTimeRecoveryDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootPointInTimeRecoveryDemo.class, args);
    }
}

@Configuration
class PitrSecurityConfiguration {
    @Bean
    UserDetailsService pitrUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("PITR_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain pitrSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/pitr/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record PitrBaseBackup(long id, String name, String directory,
                      Instant startedAt, Instant completedAt, String status) {}

record CreatePitrPlanRequest(
        @NotNull Long baseBackupId,
        @NotNull Instant recoveryTarget,
        @NotBlank String targetEnvironment,
        String reason) {}

record PitrPlanView(
        long id, long baseBackupId, String backupName,
        Instant recoveryTarget, String targetEnvironment,
        String status, String requestedBy, String reason,
        Instant createdAt, Instant validatedAt, String validationMessage) {}

record PitrAuditEvent(
        long id, long planId, String eventType,
        String actor, String details, Instant createdAt) {}

record PitrValidationResult(boolean valid, String message,
                            long walSegmentsListed, Instant recoveryTarget) {}

@Repository
class PitrRepository {
    private final JdbcTemplate jdbc;

    PitrRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<PitrBaseBackup> baseBackups() {
        return jdbc.query("""
                SELECT id,backup_name,backup_directory,started_at,completed_at,status
                FROM sb_pitr_base_backups
                WHERE status='COMPLETED'
                ORDER BY completed_at DESC,id DESC
                LIMIT 100
                """, (rs, row) -> new PitrBaseBackup(
                rs.getLong("id"), rs.getString("backup_name"),
                rs.getString("backup_directory"),
                instant(rs.getTimestamp("started_at")),
                instant(rs.getTimestamp("completed_at")),
                rs.getString("status")));
    }

    PitrBaseBackup baseBackup(long id) {
        List<PitrBaseBackup> rows = jdbc.query("""
                SELECT id,backup_name,backup_directory,started_at,completed_at,status
                FROM sb_pitr_base_backups
                WHERE id=? AND status='COMPLETED'
                """, (rs, row) -> new PitrBaseBackup(
                rs.getLong("id"), rs.getString("backup_name"),
                rs.getString("backup_directory"),
                instant(rs.getTimestamp("started_at")),
                instant(rs.getTimestamp("completed_at")),
                rs.getString("status")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    long createPlan(PitrBaseBackup backup, Instant target, String environment,
                    String actor, String reason) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_pitr_plans
                  (base_backup_id,backup_name,recovery_target,target_environment,
                   status,requested_by,reason)
                VALUES (?,?,?,?,'PENDING_VALIDATION',?,?)
                RETURNING id
                """, Long.class, backup.id(), backup.name(),
                Timestamp.from(target), environment, actor, reason);
        if (id == null) throw new IllegalStateException("Could not create PITR plan.");
        audit(id, "PLAN_CREATED", actor,
                "PITR plan created for target " + target + ".");
        return id;
    }

    PitrPlanView plan(long id) {
        List<PitrPlanView> rows = jdbc.query(
                "SELECT * FROM sb_pitr_plans WHERE id=?",
                (rs, row) -> new PitrPlanView(
                        rs.getLong("id"), rs.getLong("base_backup_id"),
                        rs.getString("backup_name"),
                        instant(rs.getTimestamp("recovery_target")),
                        rs.getString("target_environment"), rs.getString("status"),
                        rs.getString("requested_by"), rs.getString("reason"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("validated_at")),
                        rs.getString("validation_message")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<PitrPlanView> plans(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_pitr_plans
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> new PitrPlanView(
                rs.getLong("id"), rs.getLong("base_backup_id"),
                rs.getString("backup_name"),
                instant(rs.getTimestamp("recovery_target")),
                rs.getString("target_environment"), rs.getString("status"),
                rs.getString("requested_by"), rs.getString("reason"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("validated_at")),
                rs.getString("validation_message")), limit);
    }

    @Transactional
    void validation(long id, boolean valid, String actor, String message) {
        jdbc.update("""
                UPDATE sb_pitr_plans
                SET status=?,validated_at=CURRENT_TIMESTAMP,validation_message=?
                WHERE id=?
                """, valid ? "VALIDATED" : "VALIDATION_FAILED", message, id);
        audit(id, valid ? "PITR_PREFLIGHT_PASSED" : "PITR_PREFLIGHT_FAILED",
                actor, message);
    }

    List<PitrAuditEvent> audit(long id) {
        return jdbc.query("""
                SELECT * FROM sb_pitr_audit
                WHERE plan_id=? ORDER BY created_at,id
                """, (rs, row) -> new PitrAuditEvent(
                rs.getLong("id"), rs.getLong("plan_id"),
                rs.getString("event_type"), rs.getString("actor"),
                rs.getString("details"), instant(rs.getTimestamp("created_at"))), id);
    }

    private void audit(long id, String type, String actor, String details) {
        jdbc.update("""
                INSERT INTO sb_pitr_audit(plan_id,event_type,actor,details)
                VALUES (?,?,?,?)
                """, id, type, actor, details);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}

@Service
class PitrPlanningService {
    private static final Pattern WAL_NAME =
            Pattern.compile("[0-9A-F]{24}");
    private final PitrRepository repository;
    private final Path baseBackupRoot;
    private final Path walArchiveRoot;

    PitrPlanningService(PitrRepository repository,
            @Value("${backup.pitr.base-backup-directory}") String baseDirectory,
            @Value("${backup.pitr.wal-archive-directory}") String walDirectory) {
        this.repository = repository;
        this.baseBackupRoot = Path.of(baseDirectory).toAbsolutePath().normalize();
        this.walArchiveRoot = Path.of(walDirectory).toAbsolutePath().normalize();
    }

    List<PitrBaseBackup> backups() {
        return repository.baseBackups();
    }

    PitrPlanView create(CreatePitrPlanRequest input, String actor) {
        PitrBaseBackup backup = repository.baseBackup(input.baseBackupId());
        if (backup == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Completed base backup not found.");
        }
        if (input.recoveryTarget().isBefore(backup.completedAt())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Recovery target must be at or after the base backup completion time.");
        }
        if (input.recoveryTarget().isAfter(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Recovery target cannot be in the future.");
        }
        String environment = input.targetEnvironment().trim();
        if (!environment.matches("[A-Za-z0-9_-]{2,40}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Target environment must be 2-40 letters, digits, underscores or hyphens.");
        }
        String reason = input.reason() == null ? "" : input.reason().trim();
        if (reason.length() > 500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Reason must be 500 characters or fewer.");
        }
        long id = repository.createPlan(backup, input.recoveryTarget(),
                environment, actor, reason);
        return get(id);
    }

    PitrPlanView get(long id) {
        PitrPlanView plan = repository.plan(id);
        if (plan == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "PITR plan not found.");
        return plan;
    }

    List<PitrPlanView> plans(int limit) {
        return repository.plans(Math.max(1, Math.min(limit, 100)));
    }

    List<PitrAuditEvent> audit(long id) {
        get(id);
        return repository.audit(id);
    }

    PitrValidationResult validate(long id, String actor) {
        PitrPlanView plan = get(id);
        if (!"PENDING_VALIDATION".equals(plan.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only pending plans can be validated.");
        }

        boolean valid = false;
        long segmentCount = 0;
        String message;
        try {
            Path backupRoot = baseBackupRoot.toRealPath();
            Path walRoot = walArchiveRoot.toRealPath();

            PitrBaseBackup backup = repository.baseBackup(plan.baseBackupId());
            if (backup == null) throw new IOException("Base backup is no longer completed.");

            Path recorded = Path.of(backup.directory()).toAbsolutePath().normalize();
            if (!recorded.startsWith(backupRoot)) {
                throw new IOException("Registered backup directory is outside configured root.");
            }
            Path realBackup = recorded.toRealPath();
            if (!realBackup.startsWith(backupRoot) || !Files.isDirectory(realBackup)) {
                throw new IOException("Base backup directory is missing or outside configured root.");
            }

            Path manifest = walRoot.resolve("wal-archive.manifest").normalize();
            if (!manifest.startsWith(walRoot) || !Files.isRegularFile(manifest)) {
                throw new IOException("WAL archive manifest is missing.");
            }

            Set<String> walSegments = new HashSet<>();
            for (String line : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
                String name = line.trim().toUpperCase();
                if (name.isEmpty() || name.startsWith("#")) continue;
                if (!WAL_NAME.matcher(name).matches()) {
                    throw new IOException("Manifest contains an invalid WAL segment name.");
                }
                walSegments.add(name);
            }
            segmentCount = walSegments.size();
            if (walSegments.isEmpty()) throw new IOException("WAL manifest is empty.");

            // This demo cannot infer timeline/LSN coverage from filenames alone.
            // It reports inventory presence, not proof of continuous WAL coverage.
            if (plan.recoveryTarget().isBefore(backup.completedAt())) {
                throw new IOException("Target precedes base backup completion.");
            }
            valid = true;
            message = "Preflight passed: base-backup directory exists and the WAL "
                    + "manifest contains " + segmentCount + " syntactically valid "
                    + "segment names. Continuous WAL coverage, timeline compatibility, "
                    + "checksums and target LSN still require operator verification. "
                    + "No recovery was executed.";
        } catch (Exception e) {
            message = "Preflight failed: " + e.getClass().getSimpleName()
                    + ": " + safe(e.getMessage());
        }

        repository.validation(id, valid, actor, message);
        return new PitrValidationResult(valid, message, segmentCount,
                plan.recoveryTarget());
    }

    private String safe(String value) {
        if (value == null) return "No additional details.";
        String cleaned = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return cleaned.substring(0, Math.min(cleaned.length(), 350));
    }
}

@RestController
@RequestMapping("/api/pitr")
class PitrController {
    private final PitrPlanningService service;

    PitrController(PitrPlanningService service) {
        this.service = service;
    }

    @GetMapping("/base-backups")
    List<PitrBaseBackup> backups() {
        return service.backups();
    }

    @PostMapping("/plans")
    @ResponseStatus(HttpStatus.CREATED)
    PitrPlanView create(@Valid @RequestBody CreatePitrPlanRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.create(request, auth.getName());
    }

    @GetMapping("/plans")
    List<PitrPlanView> plans(@RequestParam(defaultValue = "50") int limit) {
        return service.plans(limit);
    }

    @GetMapping("/plans/{id}")
    PitrPlanView get(@PathVariable long id) {
        return service.get(id);
    }

    @GetMapping("/plans/{id}/audit")
    List<PitrAuditEvent> audit(@PathVariable long id) {
        return service.audit(id);
    }

    @PostMapping("/plans/{id}/validate")
    PitrValidationResult validate(@PathVariable long id,
            org.springframework.security.core.Authentication auth) {
        return service.validate(id, auth.getName());
    }
}

/*
 * Schema additions:
 *
 * CREATE TABLE IF NOT EXISTS sb_pitr_base_backups (
 *   id BIGSERIAL PRIMARY KEY,
 *   backup_name VARCHAR(255) NOT NULL,
 *   backup_directory VARCHAR(1000) NOT NULL,
 *   started_at TIMESTAMPTZ NOT NULL,
 *   completed_at TIMESTAMPTZ NOT NULL,
 *   status VARCHAR(20) NOT NULL CHECK (status IN ('COMPLETED','FAILED')),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_pitr_plans (
 *   id BIGSERIAL PRIMARY KEY,
 *   base_backup_id BIGINT NOT NULL REFERENCES sb_pitr_base_backups(id),
 *   backup_name VARCHAR(255) NOT NULL,
 *   recovery_target TIMESTAMPTZ NOT NULL,
 *   target_environment VARCHAR(40) NOT NULL,
 *   status VARCHAR(24) NOT NULL CHECK
 *     (status IN ('PENDING_VALIDATION','VALIDATED','VALIDATION_FAILED')),
 *   requested_by VARCHAR(80) NOT NULL,
 *   reason VARCHAR(500) NOT NULL DEFAULT '',
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   validated_at TIMESTAMPTZ,
 *   validation_message VARCHAR(1000)
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_pitr_audit (
 *   id BIGSERIAL PRIMARY KEY,
 *   plan_id BIGINT NOT NULL REFERENCES sb_pitr_plans(id) ON DELETE CASCADE,
 *   event_type VARCHAR(40) NOT NULL,
 *   actor VARCHAR(80) NOT NULL,
 *   details VARCHAR(1000) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * Example application.properties:
 * spring.datasource.url=${DB_URL}
 * spring.datasource.username=${DB_USER}
 * spring.datasource.password=${DB_PASSWORD}
 * backup.pitr.base-backup-directory=${BASE_BACKUP_DIRECTORY}
 * backup.pitr.wal-archive-directory=${WAL_ARCHIVE_DIRECTORY}
 *
 * Example WAL manifest:
 *   # inventory generated by archive management process
 *   00000001000000000000000A
 *   00000001000000000000000B
 *
 * Test outline:
 * 1. Apply the schema and populate sb_pitr_base_backups from verified backup
 *    catalog metadata. Point backup_directory to a real base-backup directory.
 * 2. Configure the WAL archive directory and create wal-archive.manifest.
 * 3. Authenticate with a user from sb_users.
 * 4. GET /api/pitr/base-backups.
 * 5. POST /api/pitr/plans with baseBackupId, recoveryTarget (ISO-8601),
 *    targetEnvironment and reason.
 * 6. POST /api/pitr/plans/{id}/validate and inspect the audit record.
 *
 * Critical production caveat:
 * A valid plan is not proof that PITR can reach the requested instant.
 * Determine the required WAL segment range and timeline from PostgreSQL
 * metadata; verify every segment and history file, checksums, archive continuity,
 * base-backup integrity, PostgreSQL major-version compatibility and recovery
 * target semantics. Perform recovery only on a separate, approved recovery host.
 */
