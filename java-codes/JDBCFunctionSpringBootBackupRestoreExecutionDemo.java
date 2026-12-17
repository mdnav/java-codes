/*
 * Program 217: Spring Boot Controlled PostgreSQL Backup Restore Execution
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * Required properties / environment:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   backup.restore.directory=${BACKUP_DIRECTORY}
 *   backup.restore.pg-restore=${PG_RESTORE_PATH:pg_restore}
 *   backup.restore.target-jdbc-url=${RESTORE_TARGET_JDBC_URL}
 *   backup.restore.allowed-host=${RESTORE_ALLOWED_HOST}
 *   backup.restore.enabled=${RESTORE_EXECUTION_ENABLED:false}
 *   backup.restore.timeout-seconds=${RESTORE_TIMEOUT_SECONDS:900}
 *
 * Target safety policy:
 *   - execution is disabled unless RESTORE_EXECUTION_ENABLED=true;
 *   - target database name must start with "recovery_";
 *   - target host must exactly match RESTORE_ALLOWED_HOST;
 *   - two different authenticated users are required (requester and approver);
 *   - backup path must remain inside BACKUP_DIRECTORY;
 *   - pg_restore uses argument arrays (never a shell) and a single transaction;
 *   - password is supplied through the child process environment, not argv.
 *
 * APIs:
 *   POST /api/backup-restores/requests/{id}/approve
 *   POST /api/backup-restores/requests/{id}/execute
 *   GET  /api/backup-restores/executions/{id}
 *
 * This is an educational controlled-recovery example, not a substitute for
 * tested disaster-recovery procedures. Run only against a disposable,
 * isolated recovery database. pg_restore --clean can drop objects in that
 * target database. Do not point this configuration at production.
 *
 * Integrates with Program 216's sb_restore_requests and sb_restore_audit.
 */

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
import java.util.concurrent.TimeUnit;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRestoreExecutionDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootBackupRestoreExecutionDemo.class, args);
    }
}

@Configuration
class RestoreExecutionSecurityConfiguration {
    @Bean
    UserDetailsService restoreExecutionUsers(JdbcTemplate jdbc) {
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
    SecurityFilterChain restoreExecutionSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/backup-restores/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record RestoreExecutionView(long id, long restoreRequestId, String status,
        String requestedBy, String approvedBy, String targetDatabase,
        Instant startedAt, Instant finishedAt, Integer exitCode, String message) {}

@Repository
class RestoreExecutionRepository {
    private final JdbcTemplate jdbc;
    RestoreExecutionRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional
    long approve(long requestId, String approver) {
        int changed = jdbc.update("""
                UPDATE sb_restore_requests
                SET execution_approved_by=?,execution_approved_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='VALIDATED'
                  AND requested_by<>?
                  AND execution_approved_by IS NULL
                """, approver, requestId, approver);
        if (changed != 1) {
            throw new IllegalStateException(
                    "Request must be VALIDATED, unapproved, and approved by a different user.");
        }
        audit(requestId, "EXECUTION_APPROVED", approver,
                "Second-person approval recorded. No restore has run yet.");
        return requestId;
    }

    @Transactional
    long start(long requestId, String actor, String targetDatabase) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_restore_executions
                  (restore_request_id,status,started_by,target_database,started_at)
                SELECT id,'RUNNING',?,?,CURRENT_TIMESTAMP
                FROM sb_restore_requests
                WHERE id=? AND status='VALIDATED'
                  AND execution_approved_by IS NOT NULL
                  AND execution_approved_by<>requested_by
                RETURNING id
                """, Long.class, actor, targetDatabase, requestId);
        if (id == null) throw new IllegalStateException(
                "Restore request is not validated and independently approved.");
        audit(requestId, "RESTORE_STARTED", actor,
                "Restore execution " + id + " started against " + targetDatabase + ".");
        return id;
    }

    @Transactional
    void finish(long executionId, long requestId, boolean success,
                Integer exitCode, String message, String actor) {
        jdbc.update("""
                UPDATE sb_restore_executions
                SET status=?,finished_at=CURRENT_TIMESTAMP,exit_code=?,message=?
                WHERE id=? AND status='RUNNING'
                """, success ? "SUCCEEDED" : "FAILED", exitCode, message, executionId);
        jdbc.update("""
                UPDATE sb_restore_requests SET status=?
                WHERE id=? AND status='VALIDATED'
                """, success ? "RESTORED" : "RESTORE_FAILED", requestId);
        audit(requestId, success ? "RESTORE_SUCCEEDED" : "RESTORE_FAILED",
                actor, "Execution " + executionId + ": " + message);
    }

    RestoreExecutionView execution(long id) {
        List<RestoreExecutionView> rows = jdbc.query("""
                SELECT e.id,e.restore_request_id,e.status,e.started_by,
                       r.execution_approved_by,e.target_database,e.started_at,
                       e.finished_at,e.exit_code,e.message
                FROM sb_restore_executions e
                JOIN sb_restore_requests r ON r.id=e.restore_request_id
                WHERE e.id=?
                """, (rs, row) -> {
            Timestamp started = rs.getTimestamp("started_at");
            Timestamp finished = rs.getTimestamp("finished_at");
            int code = rs.getInt("exit_code");
            Integer exitCode = rs.wasNull() ? null : code;
            return new RestoreExecutionView(
                    rs.getLong("id"), rs.getLong("restore_request_id"),
                    rs.getString("status"), rs.getString("started_by"),
                    rs.getString("execution_approved_by"),
                    rs.getString("target_database"),
                    started == null ? null : started.toInstant(),
                    finished == null ? null : finished.toInstant(),
                    exitCode, rs.getString("message"));
        }, id);
        if (rows.isEmpty()) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Restore execution not found.");
        return rows.get(0);
    }

    private void audit(long requestId, String type, String actor, String details) {
        jdbc.update("""
                INSERT INTO sb_restore_audit(restore_request_id,event_type,actor,details)
                VALUES (?,?,?,?)
                """, requestId, type, actor, details);
    }
}

@Service
class RestoreExecutionService {
    private final RestoreExecutionRepository executions;
    private final JdbcTemplate jdbc;
    private final Path backupRoot;
    private final String pgRestore;
    private final String targetJdbcUrl;
    private final String allowedHost;
    private final String targetPassword;
    private final boolean enabled;
    private final long timeoutSeconds;

    RestoreExecutionService(RestoreExecutionRepository executions, JdbcTemplate jdbc,
            @Value("${backup.restore.directory}") String backupDirectory,
            @Value("${backup.restore.pg-restore:pg_restore}") String pgRestore,
            @Value("${backup.restore.target-jdbc-url:}") String targetJdbcUrl,
            @Value("${backup.restore.allowed-host:}") String allowedHost,
            @Value("${backup.restore.enabled:false}") boolean enabled,
            @Value("${backup.restore.timeout-seconds:900}") long timeoutSeconds) {
        this.executions = executions;
        this.jdbc = jdbc;
        this.backupRoot = Path.of(backupDirectory).toAbsolutePath().normalize();
        this.pgRestore = pgRestore;
        this.targetJdbcUrl = targetJdbcUrl;
        this.allowedHost = allowedHost;
        this.enabled = enabled;
        this.timeoutSeconds = Math.max(30, Math.min(timeoutSeconds, 3600));
        this.targetPassword = System.getenv("PGRESTORE_TARGET_PASSWORD");
    }

    long approve(long requestId, String actor) {
        try {
            return executions.approve(requestId, actor);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    RestoreExecutionView execute(long requestId, String actor) {
        if (!enabled) throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Restore execution is disabled. Explicitly enable it only in an isolated recovery environment.");
        Target target = validateTarget();
        RestoreInput input = loadValidatedRequest(requestId);
        if (actor.equals(input.requestedBy())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "The requester cannot execute their own restore request.");
        }
        if (input.approvedBy() == null || input.approvedBy().equals(input.requestedBy()) ||
                input.approvedBy().equals(actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "A distinct approver and executor are required.");
        }

        Path file = resolveBackup(input.fileName());
        long executionId;
        try {
            executionId = executions.start(requestId, actor, target.database());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }

        boolean success = false;
        Integer exitCode = null;
        String message;
        try {
            ProcessBuilder builder = new ProcessBuilder(
                    pgRestore, "--clean", "--if-exists", "--exit-on-error",
                    "--single-transaction", "--no-owner", "--no-privileges",
                    "--dbname=" + targetJdbcUrl, file.toString());
            builder.redirectErrorStream(true);
            if (targetPassword != null && !targetPassword.isBlank()) {
                builder.environment().put("PGPASSWORD", targetPassword);
            }
            Process process = builder.start();
            boolean completed = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!completed) {
                process.destroy();
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
                throw new IOException("Restore process exceeded configured timeout.");
            }
            exitCode = process.exitValue();
            String output;
            try (var stream = process.getInputStream()) {
                output = new String(stream.readNBytes(6000), StandardCharsets.UTF_8);
            }
            success = exitCode == 0;
            message = success ? "pg_restore completed successfully. " + safe(output)
                    : "pg_restore exited with code " + exitCode + ". " + safe(output);
        } catch (Exception e) {
            message = "Restore execution error: " + e.getClass().getSimpleName()
                    + ": " + safe(e.getMessage());
        }
        executions.finish(executionId, requestId, success, exitCode, message, actor);
        return executions.execution(executionId);
    }

    RestoreExecutionView execution(long id) { return executions.execution(id); }

    private RestoreInput loadValidatedRequest(long id) {
        List<RestoreInput> rows = jdbc.query("""
                SELECT backup_file_name,status,requested_by,execution_approved_by
                FROM sb_restore_requests WHERE id=?
                """, (rs, n) -> new RestoreInput(rs.getString("backup_file_name"),
                rs.getString("status"), rs.getString("requested_by"),
                rs.getString("execution_approved_by")), id);
        if (rows.isEmpty()) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Restore request not found.");
        RestoreInput input = rows.get(0);
        if (!"VALIDATED".equals(input.status())) throw new ResponseStatusException(
                HttpStatus.CONFLICT, "Only validated requests can be executed.");
        return input;
    }

    private Path resolveBackup(String fileName) {
        try {
            Path root = backupRoot.toRealPath();
            Path file = root.resolve(fileName).normalize();
            if (!file.startsWith(root)) throw new IOException("Backup path escapes root.");
            Path real = file.toRealPath();
            if (!real.startsWith(root) || !Files.isRegularFile(real))
                throw new IOException("Backup file is not a regular file inside backup root.");
            return real;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Backup file validation failed: " + safe(e.getMessage()));
        }
    }

    private Target validateTarget() {
        try {
            if (targetJdbcUrl == null || !targetJdbcUrl.startsWith("jdbc:postgresql://"))
                throw new IllegalArgumentException("A PostgreSQL recovery JDBC URL is required.");
            java.net.URI uri = java.net.URI.create(targetJdbcUrl.substring("jdbc:".length()));
            String host = uri.getHost();
            String path = uri.getPath();
            String database = path == null ? "" : path.replaceFirst("^/", "");
            if (host == null || allowedHost == null || allowedHost.isBlank()
                    || !host.equalsIgnoreCase(allowedHost))
                throw new IllegalArgumentException("Target host does not match allowed recovery host.");
            if (!database.matches("recovery_[A-Za-z0-9_]+"))
                throw new IllegalArgumentException("Target database must start with recovery_.");
            return new Target(database);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsafe restore target configuration: " + safe(e.getMessage()));
        }
    }

    private String safe(String value) {
        if (value == null || value.isBlank()) return "No additional output.";
        String s = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return s.substring(0, Math.min(1200, s.length()));
    }

    private record RestoreInput(String fileName, String status,
                                String requestedBy, String approvedBy) {}
    private record Target(String database) {}
}

@RestController
@RequestMapping("/api/backup-restores")
class RestoreExecutionController {
    private final RestoreExecutionService service;
    RestoreExecutionController(RestoreExecutionService service) { this.service = service; }

    @PostMapping("/requests/{id}/approve")
    public Map<String, Object> approve(@PathVariable long id,
            org.springframework.security.core.Authentication auth) {
        service.approve(id, auth.getName());
        return Map.of("restoreRequestId", id, "status", "APPROVED_FOR_EXECUTION");
    }

    @PostMapping("/requests/{id}/execute")
    public RestoreExecutionView execute(@PathVariable long id,
            org.springframework.security.core.Authentication auth) {
        return service.execute(id, auth.getName());
    }

    @GetMapping("/executions/{id}")
    public RestoreExecutionView execution(@PathVariable long id) {
        return service.execution(id);
    }
}

/*
 * Migration to apply after Program 216:
 *
 * ALTER TABLE sb_restore_requests
 *   ADD COLUMN IF NOT EXISTS execution_approved_by VARCHAR(80),
 *   ADD COLUMN IF NOT EXISTS execution_approved_at TIMESTAMPTZ;
 *
 * ALTER TABLE sb_restore_requests DROP CONSTRAINT IF EXISTS
 *   sb_restore_requests_status_check;
 * ALTER TABLE sb_restore_requests ADD CONSTRAINT
 *   sb_restore_requests_status_check CHECK (status IN
 *   ('PENDING_VALIDATION','VALIDATED','VALIDATION_FAILED',
 *    'RESTORED','RESTORE_FAILED'));
 *
 * CREATE TABLE IF NOT EXISTS sb_restore_executions (
 *   id BIGSERIAL PRIMARY KEY,
 *   restore_request_id BIGINT NOT NULL REFERENCES sb_restore_requests(id),
 *   status VARCHAR(16) NOT NULL CHECK
 *     (status IN ('RUNNING','SUCCEEDED','FAILED')),
 *   started_by VARCHAR(80) NOT NULL,
 *   target_database VARCHAR(128) NOT NULL,
 *   started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   finished_at TIMESTAMPTZ,
 *   exit_code INTEGER,
 *   message VARCHAR(1500)
 * );
 *
 * Test only on disposable infrastructure:
 * 1. Apply this migration and configure a dedicated recovery PostgreSQL host.
 * 2. Create an empty database named recovery_training and set the exact
 *    RESTORE_ALLOWED_HOST value.
 * 3. Set RESTORE_EXECUTION_ENABLED=true only for the isolated test environment.
 * 4. Supply PGRESTORE_TARGET_PASSWORD through the process environment.
 * 5. Create and validate a restore request using Program 216.
 * 6. Approve as a second user, then execute as a third distinct user.
 * 7. Inspect GET /api/backup-restores/executions/{id} and audit history.
 *
 * Limitations to address before production: asynchronous job queue, durable
 * process supervision across application restarts, log redaction, secret
 * manager integration, database creation/ownership strategy, checksum and
 * provenance verification, cancellation, and post-restore integrity tests.
 */
