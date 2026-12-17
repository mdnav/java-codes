/*
 * Program 216: Spring Boot PostgreSQL Backup Restore Management Demo
 * Java 17+, Spring Boot 3.x: web, jdbc, security, validation, PostgreSQL driver.
 *
 * Properties:
 * spring.datasource.url=${DB_URL}
 * spring.datasource.username=${DB_USER}
 * spring.datasource.password=${DB_PASSWORD}
 * backup.restore.directory=${BACKUP_DIRECTORY}
 * backup.restore.pg-restore=${PG_RESTORE_PATH:pg_restore}
 *
 * APIs:
 * GET  /api/backup-restores/backups
 * POST /api/backup-restores/requests       {"backupRunId":1,"reason":"Recovery drill"}
 * GET  /api/backup-restores/requests
 * GET  /api/backup-restores/requests/{id}/audit
 * POST /api/backup-restores/requests/{id}/validate
 *
 * Safety: this demo NEVER runs pg_restore against a database. It verifies that
 * the selected completed backup is inside the configured directory and runs
 * pg_restore --list to inspect archive readability. Actual recovery must be a
 * separate, approved operation against an isolated recovery database.
 *
 * Reads sb_backup_runs (Program 212) and sb_users. Adds the two tables shown
 * below. Uses HTTP Basic for learning only; use HTTPS and OIDC/JWT in production.
 */

import jakarta.validation.Valid;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRestoreManagementDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootBackupRestoreManagementDemo.class, args);
    }
}

@Configuration
class RestoreSecurityConfiguration {
    @Bean
    UserDetailsService restoreUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("BACKUP_RESTORE_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain restoreSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/backup-restores/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record RestoreBackup(long id, String fileName, long sizeBytes,
                     Instant completedAt, String status) {}
record CreateRestoreRequest(@NotNull Long backupRunId, String reason) {}
record RestoreRequestView(long id, long backupRunId, String fileName,
        String status, String requestedBy, String reason, Instant createdAt,
        Instant validatedAt, String validationMessage) {}
record RestoreAudit(long id, long requestId, String eventType,
        String actor, String details, Instant createdAt) {}

@Repository
class RestoreRepository {
    private final JdbcTemplate jdbc;
    RestoreRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    List<RestoreBackup> backups() {
        return jdbc.query("""
                SELECT id,file_name,file_size_bytes,finished_at,status
                FROM sb_backup_runs WHERE status='COMPLETED'
                ORDER BY finished_at DESC,id DESC LIMIT 200
                """, (rs, n) -> {
            Timestamp t = rs.getTimestamp("finished_at");
            return new RestoreBackup(rs.getLong("id"), rs.getString("file_name"),
                    rs.getLong("file_size_bytes"), t == null ? null : t.toInstant(),
                    rs.getString("status"));
        });
    }

    RestoreBackup backup(long id) {
        List<RestoreBackup> rows = jdbc.query("""
                SELECT id,file_name,file_size_bytes,finished_at,status
                FROM sb_backup_runs WHERE id=? AND status='COMPLETED'
                """, (rs, n) -> {
            Timestamp t = rs.getTimestamp("finished_at");
            return new RestoreBackup(rs.getLong("id"), rs.getString("file_name"),
                    rs.getLong("file_size_bytes"), t == null ? null : t.toInstant(),
                    rs.getString("status"));
        }, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    long create(long backupId, String file, String actor, String reason) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_restore_requests
                  (backup_run_id,backup_file_name,status,requested_by,reason)
                VALUES (?,?,'PENDING_VALIDATION',?,?) RETURNING id
                """, Long.class, backupId, file, actor, reason);
        if (id == null) throw new IllegalStateException("Request insert failed.");
        audit(id, "REQUEST_CREATED", actor, "Restore validation request created.");
        return id;
    }

    RestoreRequestView get(long id) {
        List<RestoreRequestView> rows = jdbc.query(
                "SELECT * FROM sb_restore_requests WHERE id=?",
                (rs, n) -> mapRequest(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<RestoreRequestView> requests(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_restore_requests
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, n) -> mapRequest(rs), limit);
    }

    @Transactional
    void validation(long id, boolean valid, String actor, String message) {
        jdbc.update("""
                UPDATE sb_restore_requests SET status=?,validated_at=CURRENT_TIMESTAMP,
                  validation_message=? WHERE id=?
                """, valid ? "VALIDATED" : "VALIDATION_FAILED", message, id);
        audit(id, valid ? "ARCHIVE_VALIDATED" : "VALIDATION_FAILED", actor, message);
    }

    List<RestoreAudit> auditEvents(long id) {
        return jdbc.query("""
                SELECT * FROM sb_restore_audit
                WHERE restore_request_id=? ORDER BY created_at,id
                """, (rs, n) -> {
            Timestamp t = rs.getTimestamp("created_at");
            return new RestoreAudit(rs.getLong("id"), rs.getLong("restore_request_id"),
                    rs.getString("event_type"), rs.getString("actor"),
                    rs.getString("details"), t == null ? null : t.toInstant());
        }, id);
    }

    private void audit(long id, String type, String actor, String details) {
        jdbc.update("""
                INSERT INTO sb_restore_audit(restore_request_id,event_type,actor,details)
                VALUES (?,?,?,?)
                """, id, type, actor, details);
    }

    private RestoreRequestView mapRequest(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp validated = rs.getTimestamp("validated_at");
        return new RestoreRequestView(rs.getLong("id"), rs.getLong("backup_run_id"),
                rs.getString("backup_file_name"), rs.getString("status"),
                rs.getString("requested_by"), rs.getString("reason"),
                created == null ? null : created.toInstant(),
                validated == null ? null : validated.toInstant(),
                rs.getString("validation_message"));
    }
}

@Service
class RestoreManagementService {
    private final RestoreRepository repository;
    private final Path backupRoot;
    private final String pgRestore;
    RestoreManagementService(RestoreRepository repository,
            @Value("${backup.restore.directory}") String directory,
            @Value("${backup.restore.pg-restore:pg_restore}") String pgRestore) {
        this.repository = repository;
        this.backupRoot = Path.of(directory).toAbsolutePath().normalize();
        this.pgRestore = pgRestore;
    }

    List<RestoreBackup> backups() { return repository.backups(); }
    List<RestoreRequestView> requests(int limit) {
        return repository.requests(Math.max(1, Math.min(limit, 100)));
    }
    RestoreRequestView get(long id) {
        RestoreRequestView r = repository.get(id);
        if (r == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "Restore request not found.");
        return r;
    }
    List<RestoreAudit> audit(long id) { get(id); return repository.auditEvents(id); }

    RestoreRequestView create(CreateRestoreRequest input, String actor) {
        if (input.backupRunId() == null || input.backupRunId() < 1)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid backupRunId.");
        RestoreBackup backup = repository.backup(input.backupRunId());
        if (backup == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "Completed backup run not found.");
        String reason = input.reason() == null ? "" : input.reason().trim();
        if (reason.length() > 500)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Reason too long.");
        return get(repository.create(backup.id(), backup.fileName(), actor, reason));
    }

    RestoreRequestView validate(long id, String actor) {
        RestoreRequestView request = get(id);
        if (!"PENDING_VALIDATION".equals(request.status()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Request is not awaiting validation.");
        boolean valid = false;
        String message;
        try {
            Path root = backupRoot.toRealPath();
            Path candidate = root.resolve(request.fileName()).normalize();
            if (!candidate.startsWith(root))
                throw new IOException("Backup path escapes configured directory.");
            Path file = candidate.toRealPath();
            if (!file.startsWith(root) || !Files.isRegularFile(file))
                throw new IOException("Backup file is missing or outside configured directory.");

            Process process = new ProcessBuilder(pgRestore, "--list", file.toString())
                    .redirectErrorStream(true).start();
            boolean finished = process.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("Archive inspection timed out.");
            }
            String output;
            try (var stream = process.getInputStream()) {
                output = new String(stream.readNBytes(4096), StandardCharsets.UTF_8);
            }
            if (process.exitValue() != 0)
                throw new IOException("pg_restore could not inspect archive: " + safe(output));
            valid = true;
            message = "Backup file exists and pg_restore --list succeeded. No database was changed.";
        } catch (Exception e) {
            message = "Validation failed: " + e.getClass().getSimpleName()
                    + ": " + safe(e.getMessage());
        }
        repository.validation(id, valid, actor, message);
        return get(id);
    }

    private String safe(String text) {
        if (text == null) return "No details";
        String s = text.replaceAll("[\\r\\n\\t]+", " ").trim();
        return s.substring(0, Math.min(350, s.length()));
    }
}

@RestController
@RequestMapping("/api/backup-restores")
class RestoreManagementController {
    private final RestoreManagementService service;
    RestoreManagementController(RestoreManagementService service) {
        this.service = service;
    }
    @GetMapping("/backups")
    List<RestoreBackup> backups() { return service.backups(); }
    @PostMapping("/requests")
    @ResponseStatus(HttpStatus.CREATED)
    RestoreRequestView create(@Valid @RequestBody CreateRestoreRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.create(request, auth.getName());
    }
    @GetMapping("/requests")
    List<RestoreRequestView> requests(@RequestParam(defaultValue = "50") int limit) {
        return service.requests(limit);
    }
    @GetMapping("/requests/{id}")
    RestoreRequestView get(@PathVariable long id) { return service.get(id); }
    @GetMapping("/requests/{id}/audit")
    List<RestoreAudit> audit(@PathVariable long id) { return service.audit(id); }
    @PostMapping("/requests/{id}/validate")
    RestoreRequestView validate(@PathVariable long id,
            org.springframework.security.core.Authentication auth) {
        return service.validate(id, auth.getName());
    }
}

/*
 * Add to schema.sql after the previous programs' tables:
 *
 * CREATE TABLE IF NOT EXISTS sb_restore_requests (
 *   id BIGSERIAL PRIMARY KEY,
 *   backup_run_id BIGINT NOT NULL REFERENCES sb_backup_runs(id),
 *   backup_file_name VARCHAR(255) NOT NULL,
 *   status VARCHAR(24) NOT NULL CHECK
 *     (status IN ('PENDING_VALIDATION','VALIDATED','VALIDATION_FAILED')),
 *   requested_by VARCHAR(80) NOT NULL,
 *   reason VARCHAR(500) NOT NULL DEFAULT '',
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   validated_at TIMESTAMPTZ,
 *   validation_message VARCHAR(1000)
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_restore_audit (
 *   id BIGSERIAL PRIMARY KEY,
 *   restore_request_id BIGINT NOT NULL REFERENCES sb_restore_requests(id)
 *     ON DELETE CASCADE,
 *   event_type VARCHAR(40) NOT NULL,
 *   actor VARCHAR(80) NOT NULL,
 *   details VARCHAR(1000) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * Test:
 * 1. Apply the two tables and configure BACKUP_DIRECTORY.
 * 2. Install PostgreSQL client tools and configure PG_RESTORE_PATH if needed.
 * 3. Ensure completed backup files are stored directly in BACKUP_DIRECTORY.
 * 4. Start the app; authenticate using a user in sb_users.
 * 5. GET /api/backup-restores/backups, then POST /requests with a backupRunId.
 * 6. POST /requests/{id}/validate and inspect the request and audit events.
 *
 * A successful archive listing is not proof that a full restore will succeed.
 * Production recovery requires checksum verification, isolated restore drills,
 * explicit human approval, access controls, and post-restore integrity checks.
 */
