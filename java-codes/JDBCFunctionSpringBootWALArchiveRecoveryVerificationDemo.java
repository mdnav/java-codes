/*
 * Program 221: Spring Boot PostgreSQL WAL Archive Recovery Verification Demo
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-validation
 *   postgresql (runtime)
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   backup.verification.base-directory=${BASE_BACKUP_DIRECTORY}
 *   backup.verification.wal-directory=${WAL_ARCHIVE_DIRECTORY}
 *
 * This is a conservative recovery-readiness verifier. It:
 *   - checks registered backup metadata and backup directory presence;
 *   - checks a supplied WAL inventory manifest for valid segment names;
 *   - validates SHA-256 checksums when a checksum manifest is supplied;
 *   - records findings and a readiness score.
 *
 * It does NOT prove continuous WAL coverage, parse PostgreSQL backup_label,
 * verify timeline history semantics, or perform a restore. A successful
 * verification is a screening result, not a guarantee of recoverability.
 * Run real restore drills on isolated infrastructure.
 *
 * Manifest files:
 *   wal-archive.manifest: one 24-character uppercase WAL segment name per line.
 *   wal-checksums.sha256: standard "64-hex-digest  filename" lines.
 * The checksum manifest is optional; when present, every listed file must
 * exist and match its SHA-256 digest. Every WAL segment in the inventory must
 * have a checksum entry for the verification to pass checksum validation.
 *
 * APIs (HTTP Basic authentication):
 *   GET  /api/recovery-verification/backups
 *   POST /api/recovery-verification/runs
 *   GET  /api/recovery-verification/runs
 *   GET  /api/recovery-verification/runs/{id}
 *   GET  /api/recovery-verification/runs/{id}/findings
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@SpringBootApplication
public class JDBCFunctionSpringBootWALArchiveRecoveryVerificationDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootWALArchiveRecoveryVerificationDemo.class, args);
    }
}

@Configuration
class RecoveryVerificationSecurityConfiguration {
    @Bean
    UserDetailsService recoveryVerificationUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) {
                throw new UsernameNotFoundException("User not found.");
            }
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_VERIFICATION_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryVerificationSecurity(HttpSecurity http)
            throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-verification/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record VerificationBackup(long id, String name, String directory,
                          Instant completedAt, String status) {}

record StartVerificationRequest(@NotNull Long backupId) {}

record VerificationRun(long id, long backupId, String backupName,
                       Instant startedAt, Instant completedAt,
                       String status, int readinessScore,
                       int checksPassed, int checksFailed,
                       String summary, String requestedBy) {}

record VerificationFinding(long id, long runId, String checkName,
                           String status, String details, Instant createdAt) {}

record VerificationResult(long runId, String status, int readinessScore,
                          int checksPassed, int checksFailed,
                          List<VerificationFinding> findings,
                          String summary) {}

@Repository
class RecoveryVerificationRepository {
    private final JdbcTemplate jdbc;

    RecoveryVerificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<VerificationBackup> backups() {
        return jdbc.query("""
                SELECT id,backup_name,backup_directory,completed_at,status
                FROM sb_pitr_base_backups
                WHERE status='COMPLETED'
                ORDER BY completed_at DESC,id DESC LIMIT 100
                """, (rs, row) -> new VerificationBackup(
                rs.getLong("id"), rs.getString("backup_name"),
                rs.getString("backup_directory"),
                instant(rs.getTimestamp("completed_at")),
                rs.getString("status")));
    }

    VerificationBackup backup(long id) {
        List<VerificationBackup> rows = jdbc.query("""
                SELECT id,backup_name,backup_directory,completed_at,status
                FROM sb_pitr_base_backups
                WHERE id=? AND status='COMPLETED'
                """, (rs, row) -> new VerificationBackup(
                rs.getLong("id"), rs.getString("backup_name"),
                rs.getString("backup_directory"),
                instant(rs.getTimestamp("completed_at")),
                rs.getString("status")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    long startRun(VerificationBackup backup, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_verification_runs
                  (backup_id,backup_name,status,requested_by)
                VALUES (?,?,'RUNNING',?) RETURNING id
                """, Long.class, backup.id(), backup.name(), actor);
        if (id == null) throw new IllegalStateException("Could not create verification run.");
        return id;
    }

    @Transactional
    void addFinding(long runId, String name, String status, String details) {
        jdbc.update("""
                INSERT INTO sb_recovery_verification_findings
                  (run_id,check_name,status,details)
                VALUES (?,?,?,?)
                """, runId, name, status, details);
    }

    @Transactional
    void finishRun(long id, String status, int score, int passed,
                   int failed, String summary) {
        jdbc.update("""
                UPDATE sb_recovery_verification_runs
                SET status=?,completed_at=CURRENT_TIMESTAMP,readiness_score=?,
                    checks_passed=?,checks_failed=?,summary=?
                WHERE id=? AND status='RUNNING'
                """, status, score, passed, failed, summary, id);
    }

    VerificationRun run(long id) {
        List<VerificationRun> rows = jdbc.query("""
                SELECT * FROM sb_recovery_verification_runs WHERE id=?
                """, (rs, row) -> mapRun(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<VerificationRun> runs(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_verification_runs
                ORDER BY started_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapRun(rs), limit);
    }

    List<VerificationFinding> findings(long runId) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_verification_findings
                WHERE run_id=? ORDER BY id
                """, (rs, row) -> new VerificationFinding(
                rs.getLong("id"), rs.getLong("run_id"),
                rs.getString("check_name"), rs.getString("status"),
                rs.getString("details"), instant(rs.getTimestamp("created_at"))),
                runId);
    }

    private VerificationRun mapRun(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new VerificationRun(
                rs.getLong("id"), rs.getLong("backup_id"),
                rs.getString("backup_name"),
                instant(rs.getTimestamp("started_at")),
                instant(rs.getTimestamp("completed_at")),
                rs.getString("status"), rs.getInt("readiness_score"),
                rs.getInt("checks_passed"), rs.getInt("checks_failed"),
                rs.getString("summary"), rs.getString("requested_by"));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}

@Service
class RecoveryVerificationService {
    private static final Pattern WAL_NAME = Pattern.compile("[0-9A-F]{24}");
    private static final Pattern CHECKSUM_LINE =
            Pattern.compile("^([0-9a-fA-F]{64})\\s+\\*?(.+)$");

    private final RecoveryVerificationRepository repository;
    private final Path backupRoot;
    private final Path walRoot;

    RecoveryVerificationService(RecoveryVerificationRepository repository,
            @Value("${backup.verification.base-directory}") String backupDirectory,
            @Value("${backup.verification.wal-directory}") String walDirectory) {
        this.repository = repository;
        this.backupRoot = Path.of(backupDirectory).toAbsolutePath().normalize();
        this.walRoot = Path.of(walDirectory).toAbsolutePath().normalize();
    }

    List<VerificationBackup> backups() {
        return repository.backups();
    }

    VerificationResult verify(long backupId, String actor) {
        VerificationBackup backup = repository.backup(backupId);
        if (backup == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Completed base backup not found.");
        }

        long runId = repository.startRun(backup, actor);
        List<VerificationFinding> findings = new ArrayList<>();
        int passed = 0;
        int failed = 0;

        CheckResult backupCheck = checkBackupDirectory(backup);
        record(runId, "BASE_BACKUP_DIRECTORY", backupCheck, findings);
        if (backupCheck.passed()) passed++; else failed++;

        CheckResult manifestCheck = checkWalInventory();
        record(runId, "WAL_INVENTORY", manifestCheck, findings);
        if (manifestCheck.passed()) passed++; else failed++;

        CheckResult checksumCheck = checkChecksums();
        record(runId, "WAL_SHA256_CHECKSUMS", checksumCheck, findings);
        if (checksumCheck.passed()) passed++; else failed++;

        CheckResult metadataCheck = checkBackupMetadata(backup);
        record(runId, "BACKUP_METADATA", metadataCheck, findings);
        if (metadataCheck.passed()) passed++; else failed++;

        int score = (int) Math.round((passed * 100.0) / 4.0);
        String status = failed == 0 ? "SCREENING_PASSED" : "SCREENING_FAILED";
        String summary = "Completed " + passed + " of 4 screening checks. "
                + "Readiness score: " + score + "/100. This is not proof of "
                + "continuous WAL coverage or successful point-in-time recovery.";
        repository.finishRun(runId, status, score, passed, failed, summary);

        return new VerificationResult(runId, status, score, passed, failed,
                repository.findings(runId), summary);
    }

    List<VerificationRun> runs(int limit) {
        return repository.runs(Math.max(1, Math.min(limit, 100)));
    }

    VerificationRun get(long id) {
        VerificationRun run = repository.run(id);
        if (run == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Verification run not found.");
        return run;
    }

    List<VerificationFinding> findings(long id) {
        get(id);
        return repository.findings(id);
    }

    private CheckResult checkBackupDirectory(VerificationBackup backup) {
        try {
            Path realRoot = backupRoot.toRealPath();
            Path registered = Path.of(backup.directory()).toAbsolutePath().normalize();
            if (!registered.startsWith(backupRoot)) {
                return fail("Registered backup directory is outside configured root.");
            }
            Path realBackup = registered.toRealPath();
            if (!realBackup.startsWith(realRoot) || !Files.isDirectory(realBackup)) {
                return fail("Backup directory is missing or resolves outside configured root.");
            }
            try (var stream = Files.list(realBackup)) {
                if (stream.findAny().isEmpty()) return fail("Backup directory is empty.");
            }
            return pass("Backup directory exists, is non-empty and is under configured root.");
        } catch (Exception e) {
            return fail("Backup directory check failed: " + safe(e.getMessage()));
        }
    }

    private CheckResult checkWalInventory() {
        try {
            Path root = walRoot.toRealPath();
            Path manifest = root.resolve("wal-archive.manifest").normalize();
            if (!manifest.startsWith(root) || !Files.isRegularFile(manifest)) {
                return fail("WAL archive manifest is missing.");
            }
            Set<String> segments = new HashSet<>();
            for (String line : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
                String name = line.trim().toUpperCase(Locale.ROOT);
                if (name.isEmpty() || name.startsWith("#")) continue;
                if (!WAL_NAME.matcher(name).matches()) {
                    return fail("WAL manifest contains an invalid segment filename.");
                }
                segments.add(name);
            }
            if (segments.isEmpty()) return fail("WAL archive manifest contains no segments.");
            return pass("WAL inventory contains " + segments.size()
                    + " unique, syntactically valid segment names.");
        } catch (Exception e) {
            return fail("WAL inventory check failed: " + safe(e.getMessage()));
        }
    }

    private CheckResult checkChecksums() {
        try {
            Path root = walRoot.toRealPath();
            Path manifest = root.resolve("wal-archive.manifest").normalize();
            Path checksumFile = root.resolve("wal-checksums.sha256").normalize();
            if (!Files.isRegularFile(checksumFile)) {
                return fail("Checksum manifest wal-checksums.sha256 is missing.");
            }

            Set<String> walSegments = new HashSet<>();
            for (String line : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
                String name = line.trim().toUpperCase(Locale.ROOT);
                if (!name.isEmpty() && !name.startsWith("#")) walSegments.add(name);
            }

            Map<String, String> expected = new HashMap<>();
            for (String line : Files.readAllLines(checksumFile, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                var matcher = CHECKSUM_LINE.matcher(trimmed);
                if (!matcher.matches()) return fail("Checksum manifest contains an invalid line.");
                String filename = matcher.group(2).trim();
                if (filename.contains("/") || filename.contains("\\\\")
                        || filename.equals(".") || filename.equals("..")) {
                    return fail("Checksum manifest contains an unsafe filename.");
                }
                String key = filename.toUpperCase(Locale.ROOT);
                if (expected.putIfAbsent(key, matcher.group(1).toLowerCase(Locale.ROOT)) != null) {
                    return fail("Checksum manifest contains a duplicate filename.");
                }
            }

            if (expected.size() < walSegments.size()) {
                return fail("Checksum manifest does not contain an entry for every WAL segment.");
            }

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String segment : walSegments) {
                String expectedHash = expected.get(segment);
                if (expectedHash == null) return fail("Missing checksum for WAL segment " + segment + ".");
                Path file = root.resolve(segment).normalize();
                if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                    return fail("WAL segment file is missing: " + segment + ".");
                }
                String actualHash = HexFormat.of().formatHex(
                        digest.digest(Files.readAllBytes(file)));
                if (!MessageDigest.isEqual(
                        actualHash.getBytes(StandardCharsets.US_ASCII),
                        expectedHash.getBytes(StandardCharsets.US_ASCII))) {
                    return fail("SHA-256 checksum mismatch for " + segment + ".");
                }
                digest.reset();
            }
            return pass("SHA-256 checksums matched for all " + walSegments.size()
                    + " WAL segments listed in the inventory.");
        } catch (NoSuchAlgorithmException e) {
            return fail("SHA-256 is unavailable in this Java runtime.");
        } catch (Exception e) {
            return fail("Checksum verification failed: " + safe(e.getMessage()));
        }
    }

    private CheckResult checkBackupMetadata(VerificationBackup backup) {
        if (backup.completedAt() == null || backup.completedAt().isAfter(Instant.now())) {
            return fail("Backup completion timestamp is missing or in the future.");
        }
        return pass("Backup catalog marks this backup COMPLETED at "
                + backup.completedAt() + ".");
    }

    private void record(long runId, String name, CheckResult result,
                        List<VerificationFinding> findings) {
        repository.addFinding(runId, name, result.passed() ? "PASSED" : "FAILED",
                result.message());
    }

    private CheckResult pass(String message) {
        return new CheckResult(true, message);
    }

    private CheckResult fail(String message) {
        return new CheckResult(false, message);
    }

    private String safe(String value) {
        if (value == null) return "No additional details.";
        String cleaned = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return cleaned.substring(0, Math.min(cleaned.length(), 400));
    }

    private record CheckResult(boolean passed, String message) {}
}

@RestController
@RequestMapping("/api/recovery-verification")
class RecoveryVerificationController {
    private final RecoveryVerificationService service;

    RecoveryVerificationController(RecoveryVerificationService service) {
        this.service = service;
    }

    @GetMapping("/backups")
    List<VerificationBackup> backups() {
        return service.backups();
    }

    @PostMapping("/runs")
    @ResponseStatus(HttpStatus.CREATED)
    VerificationResult verify(@Valid @RequestBody StartVerificationRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.verify(request.backupId(), auth.getName());
    }

    @GetMapping("/runs")
    List<VerificationRun> runs(@RequestParam(defaultValue = "25") int limit) {
        return service.runs(limit);
    }

    @GetMapping("/runs/{id}")
    VerificationRun get(@PathVariable long id) {
        return service.get(id);
    }

    @GetMapping("/runs/{id}/findings")
    List<VerificationFinding> findings(@PathVariable long id) {
        return service.findings(id);
    }
}

/*
 * Schema addition:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_verification_runs (
 *   id BIGSERIAL PRIMARY KEY,
 *   backup_id BIGINT NOT NULL REFERENCES sb_pitr_base_backups(id),
 *   backup_name VARCHAR(255) NOT NULL,
 *   started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   completed_at TIMESTAMPTZ,
 *   status VARCHAR(24) NOT NULL CHECK
 *     (status IN ('RUNNING','SCREENING_PASSED','SCREENING_FAILED')),
 *   readiness_score INTEGER NOT NULL DEFAULT 0 CHECK
 *     (readiness_score BETWEEN 0 AND 100),
 *   checks_passed INTEGER NOT NULL DEFAULT 0,
 *   checks_failed INTEGER NOT NULL DEFAULT 0,
 *   summary VARCHAR(1500),
 *   requested_by VARCHAR(80) NOT NULL
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_verification_findings (
 *   id BIGSERIAL PRIMARY KEY,
 *   run_id BIGINT NOT NULL REFERENCES sb_recovery_verification_runs(id)
 *     ON DELETE CASCADE,
 *   check_name VARCHAR(60) NOT NULL,
 *   status VARCHAR(12) NOT NULL CHECK (status IN ('PASSED','FAILED')),
 *   details VARCHAR(1500) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * Setup:
 * 1. Apply the schema. It reuses sb_pitr_base_backups and sb_users.
 * 2. Configure backup and WAL archive roots.
 * 3. Place wal-archive.manifest in the WAL directory, with one WAL filename
 *    per line (24 hexadecimal characters).
 * 4. Place wal-checksums.sha256 in the WAL directory. Generate it with a
 *    trusted process, e.g. sha256sum WAL_SEGMENT_FILES > wal-checksums.sha256.
 * 5. Authenticate with a user from sb_users.
 * 6. GET /api/recovery-verification/backups.
 * 7. POST /api/recovery-verification/runs with {"backupId": 1}.
 * 8. Inspect the returned findings and persisted run history.
 *
 * Security and correctness notes:
 * - The service reads all bytes of each WAL file for SHA-256; large archives
 *   should use streaming digest computation and bounded worker execution.
 * - Only files in the configured archive root are considered. Protect that
 *   directory from untrusted writes and symlink manipulation.
 * - This sample uses a simple catalog and filesystem inventory, not PostgreSQL
 *   native backup verification. Add version, system identifier, timeline,
 *   backup_label, tablespace and continuous WAL-range checks before production.
 * - A score is a screening score, not a probability of successful recovery.
 * - Schedule isolated restore drills; only a real restore test demonstrates
 *   that a backup chain can be recovered.
 */
