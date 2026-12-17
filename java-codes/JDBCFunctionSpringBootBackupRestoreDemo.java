/*
 * Program 211: JDBC Function Spring Boot Database Backup and Restore Demo
 *
 * Dependencies (Java 17+, Spring Boot 3.x):
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * This demo manages PostgreSQL logical backups using the pg_dump and
 * pg_restore command-line tools. Install PostgreSQL client utilities and
 * ensure pg_dump, pg_restore and psql are available on the server PATH.
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *   backup.directory=${BACKUP_DIRECTORY:/var/backups/myapp}
 *   backup.database-url=${BACKUP_DATABASE_URL}
 *   backup.database-user=${BACKUP_DATABASE_USER}
 *   backup.database-password=${BACKUP_DATABASE_PASSWORD}
 *
 * Environment variables:
 *   DB_URL, DB_USER, DB_PASSWORD
 *   BACKUP_DIRECTORY, BACKUP_DATABASE_URL, BACKUP_DATABASE_USER,
 *   BACKUP_DATABASE_PASSWORD
 *
 * Endpoints (HTTP Basic in this learning example):
 *   POST /api/backup/register
 *     {"username":"admin","password":"StrongPass123"}
 *   POST /api/backup/tenants
 *     {"name":"Acme"}
 *   POST /api/backup/tenants/{tenantId}/members
 *     {"username":"operator","role":"MEMBER"}
 *   POST /api/backup/tenants/{tenantId}/backups
 *   GET  /api/backup/tenants/{tenantId}/backups
 *   POST /api/backup/tenants/{tenantId}/backups/{backupId}/verify
 *   POST /api/backup/tenants/{tenantId}/backups/{backupId}/restore
 *
 * Only a tenant OWNER can request and inspect backups or restore them.
 * The example takes a full custom-format pg_dump of the configured database.
 * The tenant ID is metadata and an authorization boundary for this demo;
 * the database dump itself is a whole-database backup, not a tenant-only dump.
 *
 * Restore is intentionally guarded: it restores into a separate target
 * database name derived from a strict allowlisted prefix, not over the live
 * source database. A real production restore process should run in a
 * controlled recovery environment with explicit approval.
 *
 * Security notes:
 *   - Never accept arbitrary shell commands, executable paths or file paths
 *     from HTTP clients.
 *   - Keep database credentials in a secret manager, not source control.
 *   - Restrict the backup directory and database role permissions.
 *   - Backups contain sensitive data; encrypt at rest and in transit.
 *   - Add off-site copies, retention policies, monitoring and restore drills.
 *   - A successful dump exit code is not proof of recoverability; verify and
 *     periodically perform isolated restore tests.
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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRestoreDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootBackupRestoreDemo.class, args);
    }
}

@Configuration
class BackupSecurityConfiguration {
    @Bean
    PasswordEncoder backupPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService backupUserDetailsService(BackupRepository repository) {
        return username -> repository.findPasswordHash(username)
                .map(hash -> User.withUsername(username).password(hash)
                        .authorities("AUTHENTICATED_USER").build())
                .orElseThrow(() -> new UsernameNotFoundException("User not found."));
    }

    @Bean
    SecurityFilterChain backupSecurityFilterChain(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/backup/register").permitAll()
                        .requestMatchers("/api/backup/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

record BackupRegisterRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record BackupTenantRequest(@NotBlank @Size(max = 120) String name) {}

record BackupMemberRequest(
        @NotBlank @Size(min = 3, max = 40) String username,
        @NotBlank @Pattern(regexp = "^(OWNER|MEMBER)$") String role) {}

record BackupRecord(long id, long tenantId, String createdBy, String fileName,
                    String status, Long fileSizeBytes, String checksumSha256,
                    Instant createdAt, String message) {}

record BackupResult(long backupId, String status, String checksumSha256) {}

@Repository
class BackupRepository {
    private final JdbcTemplate jdbc;

    BackupRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO bk_users(username,password_hash) VALUES (?,?)",
                username, passwordHash);
    }

    public Optional<String> findPasswordHash(String username) {
        return jdbc.query("SELECT password_hash FROM bk_users WHERE username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                username);
    }

    public boolean userExists(String username) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM bk_users WHERE username=?",
                Integer.class, username);
        return count != null && count > 0;
    }

    public long createTenant(String name) {
        return jdbc.queryForObject(
                "INSERT INTO bk_tenants(name) VALUES (?) RETURNING id",
                Long.class, name);
    }

    public void addMember(long tenantId, String username, String role) {
        jdbc.update("INSERT INTO bk_tenant_members(tenant_id,username,role) "
                        + "VALUES (?,?,?) ON CONFLICT (tenant_id,username) "
                        + "DO UPDATE SET role=EXCLUDED.role",
                tenantId, username, role);
    }

    public Optional<String> findRole(long tenantId, String username) {
        return jdbc.query("SELECT role FROM bk_tenant_members "
                        + "WHERE tenant_id=? AND username=?",
                rs -> rs.next() ? Optional.of(rs.getString(1)) : Optional.empty(),
                tenantId, username);
    }

    public long insertBackup(long tenantId, String actor, String fileName,
                             String status, String message) {
        return jdbc.queryForObject(
                "INSERT INTO bk_backup_records(tenant_id,created_by,file_name,status,message) "
                        + "VALUES (?,?,?, ?,?) RETURNING id",
                Long.class, tenantId, actor, fileName, status, message);
    }

    public void completeBackup(long id, long fileSize, String checksum) {
        jdbc.update("UPDATE bk_backup_records SET status='COMPLETED',"
                        + "file_size_bytes=?,checksum_sha256=?,message=NULL "
                        + "WHERE id=?",
                fileSize, checksum, id);
    }

    public void failBackup(long id, String message) {
        jdbc.update("UPDATE bk_backup_records SET status='FAILED',message=? WHERE id=?",
                message, id);
    }

    public Optional<BackupRecord> findBackup(long tenantId, long id) {
        return jdbc.query("SELECT * FROM bk_backup_records "
                        + "WHERE tenant_id=? AND id=?",
                rs -> rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty(),
                tenantId, id);
    }

    public List<BackupRecord> listBackups(long tenantId) {
        return jdbc.query("SELECT * FROM bk_backup_records "
                        + "WHERE tenant_id=? ORDER BY created_at DESC,id DESC",
                (rs, row) -> mapRecord(rs), tenantId);
    }

    private BackupRecord mapRecord(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        java.sql.Timestamp created = rs.getTimestamp("created_at");
        long size = rs.getLong("file_size_bytes");
        Long fileSize = rs.wasNull() ? null : size;
        return new BackupRecord(rs.getLong("id"), rs.getLong("tenant_id"),
                rs.getString("created_by"), rs.getString("file_name"),
                rs.getString("status"), fileSize, rs.getString("checksum_sha256"),
                created == null ? null : created.toInstant(), rs.getString("message"));
    }
}

@Service
class BackupProcessService {
    private final BackupRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final Path backupDirectory;
    private final String databaseUrl;
    private final String databaseUser;
    private final String databasePassword;

    BackupProcessService(BackupRepository repository,
                         PasswordEncoder passwordEncoder,
                         @Value("${backup.directory:/var/backups/myapp}") String directory,
                         @Value("${backup.database-url}") String databaseUrl,
                         @Value("${backup.database-user}") String databaseUser,
                         @Value("${backup.database-password}") String databasePassword) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.backupDirectory = Paths.get(directory).toAbsolutePath().normalize();
        this.databaseUrl = databaseUrl;
        this.databaseUser = databaseUser;
        this.databasePassword = databasePassword;
    }

    public void register(BackupRegisterRequest request) {
        repository.createUser(request.username(),
                passwordEncoder.encode(request.password()));
    }

    @Transactional
    public long createTenant(String actor, BackupTenantRequest request) {
        long tenantId = repository.createTenant(request.name());
        repository.addMember(tenantId, actor, "OWNER");
        return tenantId;
    }

    @Transactional
    public void addMember(long tenantId, String actor, BackupMemberRequest request) {
        requireOwner(tenantId, actor);
        if (!repository.userExists(request.username())) {
            throw new BackupUserNotFoundException();
        }
        repository.addMember(tenantId, request.username(), request.role());
    }

    public List<BackupRecord> listBackups(long tenantId, String actor) {
        requireOwner(tenantId, actor);
        return repository.listBackups(tenantId);
    }

    public BackupResult createBackup(long tenantId, String actor) {
        requireOwner(tenantId, actor);
        try {
            Files.createDirectories(backupDirectory);
            restrictDirectoryPermissions();
            long backupId = repository.insertBackup(
                    tenantId, actor, "pending.dump", "RUNNING", "Backup in progress");

            String fileName = "tenant-" + tenantId + "-backup-" + backupId + ".dump";
            Path target = backupDirectory.resolve(fileName).normalize();
            if (!target.getParent().equals(backupDirectory)) {
                throw new IllegalStateException("Invalid backup path.");
            }

            repository.updatePendingFileName(backupId, fileName);
            runPgDump(target);

            long size = Files.size(target);
            String checksum = sha256(target);
            repository.completeBackup(backupId, size, checksum);
            return new BackupResult(backupId, "COMPLETED", checksum);
        } catch (Exception exception) {
            throw new BackupOperationException("Backup failed: " + safeMessage(exception));
        }
    }

    public BackupRecord verifyBackup(long tenantId, String actor, long backupId) {
        requireOwner(tenantId, actor);
        BackupRecord record = repository.findBackup(tenantId, backupId)
                .orElseThrow(BackupResourceNotFoundException::new);
        if (!"COMPLETED".equals(record.status())) {
            throw new BackupOperationException("Only completed backups can be verified.");
        }
        Path file = resolveBackupFile(record.fileName());
        try {
            if (!Files.isRegularFile(file)
                    || Files.size(file) != record.fileSizeBytes()
                    || !sha256(file).equals(record.checksumSha256())) {
                throw new BackupOperationException("Backup file integrity check failed.");
            }
            runProcess(List.of("pg_restore", "--list", file.toString()), 60);
            return record;
        } catch (IOException exception) {
            throw new BackupOperationException("Backup verification failed.");
        }
    }

    public Map<String, String> restoreToRecoveryDatabase(
            long tenantId, String actor, long backupId) {
        requireOwner(tenantId, actor);
        BackupRecord record = repository.findBackup(tenantId, backupId)
                .orElseThrow(BackupResourceNotFoundException::new);
        if (!"COMPLETED".equals(record.status())) {
            throw new BackupOperationException("Only completed backups can be restored.");
        }

        Path file = resolveBackupFile(record.fileName());
        String targetDatabase = "recovery_tenant_" + tenantId + "_backup_" + backupId;
        try {
            if (!Files.isRegularFile(file)
                    || !sha256(file).equals(record.checksumSha256())) {
                throw new BackupOperationException("Backup file integrity check failed.");
            }

            // Create a dedicated recovery database. This never targets the live DB.
            runPsqlCreateDatabase(targetDatabase);
            runPgRestore(file, targetDatabase);
            return Map.of("status", "RESTORED_TO_RECOVERY_DATABASE",
                    "database", targetDatabase);
        } catch (IOException exception) {
            throw new BackupOperationException("Restore failed: " + safeMessage(exception));
        }
    }

    private void runPgDump(Path target) throws IOException {
        List<String> command = List.of("pg_dump", "--format=custom",
                "--no-owner", "--no-privileges",
                "--file", target.toString(), databaseUrl);
        runProcessWithPassword(command, 600);
    }

    private void runPsqlCreateDatabase(String databaseName) throws IOException {
        // databaseName is generated internally from numeric IDs, not client input.
        List<String> command = List.of("psql", databaseUrl, "-v", "ON_ERROR_STOP=1",
                "-c", "CREATE DATABASE " + databaseName);
        runProcessWithPassword(command, 60);
    }

    private void runPgRestore(Path file, String targetDatabase) throws IOException {
        // targetDatabase is generated internally and uses a fixed allowlisted prefix.
        String targetUrl = databaseUrl.replaceFirst("/[^/?]+([?].*)?$",
                "/" + targetDatabase + "$1");
        List<String> command = List.of("pg_restore", "--exit-on-error",
                "--no-owner", "--no-privileges", "--dbname", targetUrl,
                file.toString());
        runProcessWithPassword(command, 600);
    }

    private void runProcessWithPassword(List<String> command, long timeoutSeconds)
            throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("PGUSER", databaseUser);
        builder.environment().put("PGPASSWORD", databasePassword);
        builder.environment().put("PGCONNECT_TIMEOUT", "15");
        runProcess(builder, timeoutSeconds);
    }

    private void runProcess(List<String> command, long timeoutSeconds) throws IOException {
        runProcess(new ProcessBuilder(command), timeoutSeconds);
    }

    private void runProcess(ProcessBuilder builder, long timeoutSeconds) throws IOException {
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            byte[] output = process.getInputStream().readAllBytes();
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("Database utility timed out.");
            }
            if (process.exitValue() != 0) {
                String text = new String(output, java.nio.charset.StandardCharsets.UTF_8);
                throw new IOException("Database utility exited with code "
                        + process.exitValue() + ": " + limit(text, 500));
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Database utility was interrupted.", exception);
        }
    }

    private Path resolveBackupFile(String fileName) {
        if (fileName == null || !fileName.matches(
                "tenant-[0-9]+-backup-[0-9]+\\.dump")) {
            throw new BackupOperationException("Invalid backup filename.");
        }
        Path path = backupDirectory.resolve(fileName).normalize();
        if (!path.getParent().equals(backupDirectory)) {
            throw new BackupOperationException("Invalid backup path.");
        }
        return path;
    }

    private String sha256(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException exception) {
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
            // On non-POSIX filesystems, enforce permissions through OS/container policy.
        }
    }

    private void requireOwner(long tenantId, String actor) {
        if (!"OWNER".equals(repository.findRole(tenantId, actor).orElse(null))) {
            throw new BackupForbiddenException();
        }
    }

    private String safeMessage(Exception exception) {
        // Avoid returning command arguments or credentials to clients.
        return exception instanceof BackupOperationException
                ? exception.getMessage() : "See protected server logs for details.";
    }

    private String limit(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}

@Repository
class BackupRepositoryExtension {
    private final JdbcTemplate jdbc;

    BackupRepositoryExtension(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void updatePendingFileName(long id, String fileName) {
        jdbc.update("UPDATE bk_backup_records SET file_name=? WHERE id=?",
                fileName, id);
    }
}

@RestController
@RequestMapping("/api/backup")
class BackupController {
    private final BackupProcessService service;

    BackupController(BackupProcessService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(@Valid @RequestBody BackupRegisterRequest request) {
        try {
            service.register(request);
            return Map.of("message", "User registered.");
        } catch (DuplicateKeyException exception) {
            throw new BackupDuplicateUserException();
        }
    }

    @PostMapping("/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Long> createTenant(Authentication authentication,
            @Valid @RequestBody BackupTenantRequest request) {
        return Map.of("tenantId", service.createTenant(authentication.getName(), request));
    }

    @PostMapping("/tenants/{tenantId}/members")
    public Map<String, String> addMember(Authentication authentication,
            @PathVariable long tenantId,
            @Valid @RequestBody BackupMemberRequest request) {
        service.addMember(tenantId, authentication.getName(), request);
        return Map.of("message", "Member added.");
    }

    @PostMapping("/tenants/{tenantId}/backups")
    @ResponseStatus(HttpStatus.CREATED)
    public BackupResult createBackup(Authentication authentication,
            @PathVariable long tenantId) {
        return service.createBackup(tenantId, authentication.getName());
    }

    @GetMapping("/tenants/{tenantId}/backups")
    public List<BackupRecord> listBackups(Authentication authentication,
            @PathVariable long tenantId) {
        return service.listBackups(tenantId, authentication.getName());
    }

    @PostMapping("/tenants/{tenantId}/backups/{backupId}/verify")
    public Map<String, Object> verify(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long backupId) {
        BackupRecord record = service.verifyBackup(
                tenantId, authentication.getName(), backupId);
        return Map.of("verified", true, "backupId", record.id(),
                "checksumSha256", record.checksumSha256());
    }

    @PostMapping("/tenants/{tenantId}/backups/{backupId}/restore")
    public Map<String, String> restore(Authentication authentication,
            @PathVariable long tenantId, @PathVariable long backupId) {
        return service.restoreToRecoveryDatabase(
                tenantId, authentication.getName(), backupId);
    }
}

class BackupForbiddenException extends RuntimeException {}
class BackupUserNotFoundException extends RuntimeException {}
class BackupResourceNotFoundException extends RuntimeException {}
class BackupDuplicateUserException extends RuntimeException {}
class BackupOperationException extends RuntimeException {
    BackupOperationException(String message) { super(message); }
}

@RestControllerAdvice
class BackupExceptionHandler {
    @ExceptionHandler(BackupForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> forbidden() {
        return Map.of("error", "You are not authorized for this tenant or action.");
    }

    @ExceptionHandler(BackupUserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> userNotFound() {
        return Map.of("error", "User not found.");
    }

    @ExceptionHandler(BackupResourceNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> backupNotFound() {
        return Map.of("error", "Backup not found in this tenant.");
    }

    @ExceptionHandler(BackupDuplicateUserException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUser() {
        return Map.of("error", "Username is already registered.");
    }

    @ExceptionHandler(BackupOperationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> backupFailure(BackupOperationException exception) {
        return Map.of("error", exception.getMessage());
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS bk_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS bk_tenants (
 *   id BIGSERIAL PRIMARY KEY,
 *   name VARCHAR(120) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS bk_tenant_members (
 *   tenant_id BIGINT NOT NULL REFERENCES bk_tenants(id) ON DELETE CASCADE,
 *   username VARCHAR(40) NOT NULL REFERENCES bk_users(username) ON DELETE CASCADE,
 *   role VARCHAR(10) NOT NULL CHECK (role IN ('OWNER','MEMBER')),
 *   PRIMARY KEY (tenant_id,username)
 * );
 *
 * CREATE TABLE IF NOT EXISTS bk_backup_records (
 *   id BIGSERIAL PRIMARY KEY,
 *   tenant_id BIGINT NOT NULL REFERENCES bk_tenants(id) ON DELETE CASCADE,
 *   created_by VARCHAR(40) NOT NULL REFERENCES bk_users(username),
 *   file_name VARCHAR(255) NOT NULL,
 *   status VARCHAR(20) NOT NULL CHECK (status IN ('RUNNING','COMPLETED','FAILED')),
 *   file_size_bytes BIGINT,
 *   checksum_sha256 CHAR(64),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   message VARCHAR(500)
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_bk_records_tenant_created
 *   ON bk_backup_records(tenant_id,created_at DESC,id DESC);
 *
 * Implementation note for this single-file demonstration:
 *   Add updatePendingFileName(long,String) to BackupRepository itself and call
 *   repository.updatePendingFileName(...). The separate extension class above
 *   illustrates the SQL but is not injected by BackupProcessService.
 *
 * Test plan:
 *   1. Install PostgreSQL client tools and configure the backup environment.
 *   2. Register an owner and create a tenant.
 *   3. POST /tenants/{tenantId}/backups and inspect the backup record.
 *   4. Verify checksum and pg_restore --list output.
 *   5. Restore to the generated recovery database, never the live database.
 *   6. Connect to the recovery database and verify expected tables/data.
 *
 * This is an educational baseline, not a complete production backup service.
 */
