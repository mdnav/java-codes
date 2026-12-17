/*
 * Program 212: Spring Boot Automated PostgreSQL Backup Scheduling Demo
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * Install PostgreSQL client utilities (pg_dump) on the application host.
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *
 *   backup.directory=${BACKUP_DIRECTORY:/var/backups/myapp}
 *   backup.database-url=${BACKUP_DATABASE_URL}
 *   backup.database-user=${BACKUP_DATABASE_USER}
 *   backup.database-password=${BACKUP_DATABASE_PASSWORD}
 *   backup.schedule-cron=${BACKUP_CRON:0 0 2 * * *}
 *   backup.schedule-zone=${BACKUP_ZONE:UTC}
 *   backup.retention-days=${BACKUP_RETENTION_DAYS:30}
 *   backup.command-timeout-seconds=${BACKUP_TIMEOUT_SECONDS:900}
 *
 * Endpoints (HTTP Basic for this educational example):
 *   POST /api/scheduled-backup/register
 *     {"username":"admin","password":"StrongPass123"}
 *   POST /api/scheduled-backup/tenants
 *     {"name":"Acme"}
 *   POST /api/scheduled-backup/tenants/{tenantId}/members
 *     {"username":"operator","role":"OWNER"}
 *   POST /api/scheduled-backup/tenants/{tenantId}/run-now
 *   GET  /api/scheduled-backup/tenants/{tenantId}/history
 *
 * The scheduler runs a full logical dump of the configured PostgreSQL
 * database. Tenant IDs are used for authorization and audit metadata only:
 * this is NOT a tenant-filtered database export.
 *
 * The scheduled job uses a PostgreSQL advisory lock to avoid overlapping
 * executions across application instances. It writes a custom-format dump,
 * records status and SHA-256, and applies age-based retention to completed
 * backups. Failed records are retained for investigation.
 *
 * Production notes:
 * - Use a secret manager, least-privilege DB role, encrypted storage and
 *   off-site copies. Restrict backup directory permissions.
 * - Add alerting, metrics, backup catalog reconciliation and restore drills.
 * - Retention is not a substitute for legal holds or a tested recovery plan.
 * - The sample HTTP Basic setup is for learning; use OIDC/JWT and HTTPS.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@SpringBootApplication
@EnableScheduling
public class JDBCFunctionSpringBootScheduledBackupDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootScheduledBackupDemo.class, args);
    }
}

@Configuration
class ScheduledBackupSecurityConfiguration {
    @Bean
    PasswordEncoder scheduledBackupPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService scheduledBackupUserDetailsService(ScheduledBackupRepository repository) {
        return username -> repository.findPasswordHash(username)
                .map(hash -> User.withUsername(username).password(hash)
                        .authorities("AUTHENTICATED_USER").build())
                .orElseThrow(() -> new UsernameNotFoundException("User not found."));
    }

    @Bean
    SecurityFilterChain scheduledBackupSecurityFilterChain(HttpSecurity http)
            throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/scheduled-backup/register").permitAll()
                        .requestMatchers("/api/scheduled-backup/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record ScheduledBackupRegisterRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record ScheduledBackupTenantRequest(@NotBlank @Size(max = 120) String name) {}

record ScheduledBackupMemberRequest(
        @NotBlank @Size(min = 3, max = 40) String username,
        @NotBlank @Pattern(regexp = "^(OWNER|MEMBER)$") String role) {}

record ScheduledBackupRecord(long id, long tenantId, String fileName,
        String status, Long fileSizeBytes, String checksumSha256,
        Instant createdAt, String createdBy, String message) {}

@Repository
class ScheduledBackupRepository {
    private final JdbcTemplate jdbc;

    ScheduledBackupRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO sb_users(username,password_hash) VALUES (?,?)",
                username, passwordHash);
    }

    public Optional<String> findPasswordHash(String username) {
        return jdbc.query("SELECT password_hash FROM sb_users WHERE username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                username);
    }

    public boolean userExists(String username) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sb_users WHERE username=?",
                Integer.class, username);
        return count != null && count > 0;
    }

    public long createTenant(String name) {
        return jdbc.queryForObject(
                "INSERT INTO sb_tenants(name) VALUES (?) RETURNING id",
                Long.class, name);
    }

    public void addMember(long tenantId, String username, String role) {
        jdbc.update("INSERT INTO sb_tenant_members(tenant_id,username,role) "
                        + "VALUES (?,?,?) ON CONFLICT (tenant_id,username) "
                        + "DO UPDATE SET role=EXCLUDED.role",
                tenantId, username, role);
    }

    public Optional<String> findRole(long tenantId, String username) {
        return jdbc.query("SELECT role FROM sb_tenant_members "
                        + "WHERE tenant_id=? AND username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                tenantId, username);
    }

    public long insertRun(long tenantId, String actor, String fileName) {
        return jdbc.queryForObject(
                "INSERT INTO sb_backup_runs(tenant_id,created_by,file_name,status,message) "
                        + "VALUES (?,?,?,'RUNNING','Backup is running') RETURNING id",
                Long.class, tenantId, actor, fileName);
    }

    public void completeRun(long id, long size, String checksum) {
        jdbc.update("UPDATE sb_backup_runs SET status='COMPLETED',"
                        + "file_size_bytes=?,checksum_sha256=?,message=NULL,finished_at=CURRENT_TIMESTAMP "
                        + "WHERE id=?", size, checksum, id);
    }

    public void failRun(long id, String message) {
        jdbc.update("UPDATE sb_backup_runs SET status='FAILED',message=?,"
                        + "finished_at=CURRENT_TIMESTAMP WHERE id=?", message, id);
    }

    public List<ScheduledBackupRecord> history(long tenantId) {
        return jdbc.query("SELECT * FROM sb_backup_runs WHERE tenant_id=? "
                        + "ORDER BY created_at DESC,id DESC",
                (rs, row) -> map(rs), tenantId);
    }

    public List<ScheduledBackupRecord> completedBefore(LocalDate cutoff) {
        Timestamp timestamp = Timestamp.valueOf(cutoff.atStartOfDay());
        return jdbc.query("SELECT * FROM sb_backup_runs "
                        + "WHERE status='COMPLETED' AND created_at < ? ORDER BY id",
                (rs, row) -> map(rs), timestamp);
    }

    public void deleteRun(long id) {
        jdbc.update("DELETE FROM sb_backup_runs WHERE id=? AND status='COMPLETED'", id);
    }

    public boolean tryAcquireLock(long lockKey) {
        Boolean acquired = jdbc.queryForObject(
                "SELECT pg_try_advisory_lock(?)", Boolean.class, lockKey);
        return Boolean.TRUE.equals(acquired);
    }

    public void releaseLock(long lockKey) {
        jdbc.queryForObject("SELECT pg_advisory_unlock(?)", Boolean.class, lockKey);
    }

    private ScheduledBackupRecord map(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        long size = rs.getLong("file_size_bytes");
        Long nullableSize = rs.wasNull() ? null : size;
        Timestamp created = rs.getTimestamp("created_at");
        return new ScheduledBackupRecord(rs.getLong("id"), rs.getLong("tenant_id"),
                rs.getString("file_name"), rs.getString("status"), nullableSize,
                rs.getString("checksum_sha256"),
                created == null ? null : created.toInstant(),
                rs.getString("created_by"), rs.getString("message"));
    }
}

@Service
class ScheduledBackupService {
    private static final long ADVISORY_LOCK_KEY = 721904212L;

    private final ScheduledBackupRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final Path backupDirectory;
    private final String databaseUrl;
    private final String databaseUser;
    private final String databasePassword;
    private final int retentionDays;
    private final long timeoutSeconds;
    private final ZoneId scheduleZone;

    ScheduledBackupService(ScheduledBackupRepository repository,
            PasswordEncoder passwordEncoder,
            @Value("${backup.directory:/var/backups/myapp}") String directory,
            @Value("${backup.database-url}") String databaseUrl,
            @Value("${backup.database-user}") String databaseUser,
            @Value("${backup.database-password}") String databasePassword,
            @Value("${backup.retention-days:30}") int retentionDays,
            @Value("${backup.command-timeout-seconds:900}") long timeoutSeconds,
            @Value("${backup.schedule-zone:UTC}") String scheduleZone) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.backupDirectory = Paths.get(directory).toAbsolutePath().normalize();
        this.databaseUrl = databaseUrl;
        this.databaseUser = databaseUser;
        this.databasePassword = databasePassword;
        this.retentionDays = Math.max(1, retentionDays);
        this.timeoutSeconds = Math.max(30, timeoutSeconds);
        this.scheduleZone = ZoneId.of(scheduleZone);
    }

    public void register(ScheduledBackupRegisterRequest request) {
        repository.createUser(request.username(), passwordEncoder.encode(request.password()));
    }

    @Transactional
    public long createTenant(String actor, ScheduledBackupTenantRequest request) {
        long tenantId = repository.createTenant(request.name());
        repository.addMember(tenantId, actor, "OWNER");
        return tenantId;
    }

    @Transactional
    public void addMember(long tenantId, String actor, ScheduledBackupMemberRequest request) {
        requireOwner(tenantId, actor);
        if (!repository.userExists(request.username())) {
            throw new ScheduledBackupUserNotFoundException();
        }
        repository.addMember(tenantId, request.username(), request.role());
    }

    public List<ScheduledBackupRecord> history(long tenantId, String actor) {
        requireOwner(tenantId, actor);
        return repository.history(tenantId);
    }

    public Map<String, Object> runNow(long tenantId, String actor) {
        requireOwner(tenantId, actor);
        long runId = executeBackup(tenantId, actor);
        return Map.of("backupRunId", runId, "status", "COMPLETED");
    }

    @Scheduled(cron = "${backup.schedule-cron:0 0 2 * * *}",
            zone = "${backup.schedule-zone:UTC}")
    public void scheduledBackup() {
        // Tenant 0 is a system-level schedule marker, not a tenant data filter.
        executeBackup(0L, "SYSTEM_SCHEDULER");
    }

    private long executeBackup(long tenantId, String actor) {
        boolean locked = false;
        long runId = -1;
        Path target = null;
        try {
            locked = repository.tryAcquireLock(ADVISORY_LOCK_KEY);
            if (!locked) {
                throw new ScheduledBackupOperationException(
                        "Another backup job is already running.");
            }

            Files.createDirectories(backupDirectory);
            restrictDirectoryPermissions();

            String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                    .withZone(scheduleZone).format(Instant.now());
            String fileName = "database-backup-" + stamp + "-"
                    + java.util.UUID.randomUUID() + ".dump";
            target = resolveFile(fileName);

            runId = repository.insertRun(tenantId, actor, fileName);
            runPgDump(target);
            long size = Files.size(target);
            String checksum = sha256(target);
            repository.completeRun(runId, size, checksum);
            applyRetention();
            return runId;
        } catch (Exception exception) {
            if (runId > 0) {
                repository.failRun(runId, "Backup failed; inspect protected server logs.");
            }
            if (target != null) {
                try { Files.deleteIfExists(target); } catch (IOException ignored) {}
            }
            throw exception instanceof ScheduledBackupOperationException operation
                    ? operation
                    : new ScheduledBackupOperationException(
                            "Backup failed; inspect protected server logs.");
        } finally {
            if (locked) {
                try { repository.releaseLock(ADVISORY_LOCK_KEY); }
                catch (Exception ignored) {
                    // Connection closure also releases a PostgreSQL session lock.
                }
            }
        }
    }

    private void applyRetention() throws IOException {
        LocalDate cutoff = LocalDate.now(scheduleZone).minusDays(retentionDays);
        for (ScheduledBackupRecord record : repository.completedBefore(cutoff)) {
            Path file = resolveFile(record.fileName());
            Files.deleteIfExists(file);
            repository.deleteRun(record.id());
        }
    }

    private void runPgDump(Path target) throws IOException {
        ProcessBuilder builder = new ProcessBuilder("pg_dump", "--format=custom",
                "--no-owner", "--no-privileges", "--file", target.toString(), databaseUrl);
        builder.environment().put("PGUSER", databaseUser);
        builder.environment().put("PGPASSWORD", databasePassword);
        builder.environment().put("PGCONNECT_TIMEOUT", "15");
        runProcess(builder);
    }

    private void runProcess(ProcessBuilder builder) throws IOException {
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("pg_dump timed out.");
            }
            if (process.exitValue() != 0) {
                throw new IOException("pg_dump exited with code " + process.exitValue());
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("pg_dump was interrupted.", exception);
        }
    }

    private Path resolveFile(String fileName) {
        if (fileName == null || !fileName.matches(
                "database-backup-[0-9]{8}-[0-9]{6}-[0-9a-fA-F-]{36}\\.dump")) {
            throw new ScheduledBackupOperationException("Invalid backup filename.");
        }
        Path file = backupDirectory.resolve(fileName).normalize();
        if (!file.getParent().equals(backupDirectory)) {
            throw new ScheduledBackupOperationException("Backup path is outside backup directory.");
        }
        return file;
    }

    private String sha256(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

    private void restrictDirectoryPermissions() {
        try {
            Files.setPosixFilePermissions(backupDirectory,
                    Set.of(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Apply equivalent directory ACLs through the host operating system.
        }
    }

    private void requireOwner(long tenantId, String actor) {
        if (!"OWNER".equals(repository.findRole(tenantId, actor).orElse(null))) {
            throw new ScheduledBackupForbiddenException();
        }
    }
}

@RestController
@RequestMapping("/api/scheduled-backup")
class ScheduledBackupController {
    private final ScheduledBackupService service;

    ScheduledBackupController(ScheduledBackupService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(
            @Valid @RequestBody ScheduledBackupRegisterRequest request) {
        try {
            service.register(request);
            return Map.of("message", "User registered.");
        } catch (DuplicateKeyException exception) {
            throw new ScheduledBackupDuplicateUserException();
        }
    }

    @PostMapping("/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createTenant(Authentication authentication,
            @Valid @RequestBody ScheduledBackupTenantRequest request) {
        return Map.of("tenantId", service.createTenant(authentication.getName(), request));
    }

    @PostMapping("/tenants/{tenantId}/members")
    public Map<String, String> addMember(Authentication authentication,
            @PathVariable long tenantId,
            @Valid @RequestBody ScheduledBackupMemberRequest request) {
        service.addMember(tenantId, authentication.getName(), request);
        return Map.of("message", "Member added.");
    }

    @PostMapping("/tenants/{tenantId}/run-now")
    public Map<String, Object> runNow(Authentication authentication,
            @PathVariable long tenantId) {
        return service.runNow(tenantId, authentication.getName());
    }

    @GetMapping("/tenants/{tenantId}/history")
    public List<ScheduledBackupRecord> history(Authentication authentication,
            @PathVariable long tenantId) {
        return service.history(tenantId, authentication.getName());
    }
}

class ScheduledBackupForbiddenException extends RuntimeException {}
class ScheduledBackupUserNotFoundException extends RuntimeException {}
class ScheduledBackupDuplicateUserException extends RuntimeException {}
class ScheduledBackupOperationException extends RuntimeException {
    ScheduledBackupOperationException(String message) { super(message); }
}

@RestControllerAdvice
class ScheduledBackupExceptionHandler {
    @ExceptionHandler(ScheduledBackupForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> forbidden() {
        return Map.of("error", "You are not authorized for this tenant or action.");
    }

    @ExceptionHandler(ScheduledBackupUserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> userNotFound() {
        return Map.of("error", "User not found.");
    }

    @ExceptionHandler(ScheduledBackupDuplicateUserException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUser() {
        return Map.of("error", "Username is already registered.");
    }

    @ExceptionHandler(ScheduledBackupOperationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> operationFailure(ScheduledBackupOperationException exception) {
        return Map.of("error", exception.getMessage());
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS sb_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_tenants (
 *   id BIGSERIAL PRIMARY KEY,
 *   name VARCHAR(120) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_tenant_members (
 *   tenant_id BIGINT NOT NULL REFERENCES sb_tenants(id) ON DELETE CASCADE,
 *   username VARCHAR(40) NOT NULL REFERENCES sb_users(username) ON DELETE CASCADE,
 *   role VARCHAR(10) NOT NULL CHECK (role IN ('OWNER','MEMBER')),
 *   PRIMARY KEY (tenant_id,username)
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_backup_runs (
 *   id BIGSERIAL PRIMARY KEY,
 *   tenant_id BIGINT NOT NULL DEFAULT 0,
 *   created_by VARCHAR(40) NOT NULL,
 *   file_name VARCHAR(255) NOT NULL UNIQUE,
 *   status VARCHAR(12) NOT NULL CHECK (status IN ('RUNNING','COMPLETED','FAILED')),
 *   file_size_bytes BIGINT,
 *   checksum_sha256 CHAR(64),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   finished_at TIMESTAMPTZ,
 *   message VARCHAR(500)
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_sb_runs_created
 *   ON sb_backup_runs(status,created_at);
 * CREATE INDEX IF NOT EXISTS idx_sb_runs_tenant
 *   ON sb_backup_runs(tenant_id,created_at DESC,id DESC);
 *
 * IMPORTANT: tenant_id=0 is reserved for system-scheduled backups. If using
 * a foreign key to tenants, model scheduled backup ownership separately.
 *
 * Test:
 * 1. Install pg_dump and configure all environment variables.
 * 2. Register a user and create a tenant; promote a member if needed.
 * 3. Trigger POST /tenants/{tenantId}/run-now and inspect history.
 * 4. Set BACKUP_CRON to a frequent test schedule, then observe scheduled runs.
 * 5. Set BACKUP_RETENTION_DAYS to a small value in a disposable environment
 *    and verify old completed backup files and catalog rows are removed.
 * 6. Perform a separate restore drill with pg_restore before relying on backups.
 *
 * Note: scheduled jobs execute per application deployment, but the advisory
 * lock prevents simultaneous jobs only when instances share the same database.
 */
