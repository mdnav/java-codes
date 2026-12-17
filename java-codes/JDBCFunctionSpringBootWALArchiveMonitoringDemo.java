/*
 * Program 219: Spring Boot PostgreSQL WAL Archive Monitoring Demo
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   postgresql (runtime)
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   backup.wal.archive-directory=${WAL_ARCHIVE_DIRECTORY}
 *
 * This monitor combines:
 *   1. PostgreSQL pg_stat_archiver counters (when the connected DB role can read it).
 *   2. A filesystem scan of WAL segment names in the configured archive directory.
 *   3. An optional archive inventory manifest named wal-archive.manifest.
 *
 * It detects invalid filenames and missing sequence numbers only within a
 * single timeline/log segment naming range. It is an operational signal, not
 * proof of end-to-end recoverability. Timeline history files, checksums,
 * archive_command results, retention policy and actual restore drills matter.
 *
 * It does not delete WAL files, modify PostgreSQL configuration, or run recovery.
 *
 * APIs (HTTP Basic authentication):
 *   GET  /api/wal-monitor/status
 *   POST /api/wal-monitor/scan
 *   GET  /api/wal-monitor/scans
 *   GET  /api/wal-monitor/scans/{id}
 *
 * Schema additions are documented at the bottom.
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@SpringBootApplication
public class JDBCFunctionSpringBootWALArchiveMonitoringDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootWALArchiveMonitoringDemo.class, args);
    }
}

@Configuration
class WalMonitorSecurityConfiguration {
    @Bean
    UserDetailsService walMonitorUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) {
                throw new UsernameNotFoundException("User not found.");
            }
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("WAL_MONITOR_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain walMonitorSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/wal-monitor/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record PgArchiverStats(
        long archivedCount, long failedCount,
        Instant lastArchivedAt, String lastArchivedWal,
        Instant lastFailedAt, String lastFailedWal) {}

record WalScanResult(
        long id, Instant scannedAt, String scannedBy,
        long walFilesFound, long invalidFiles,
        long missingSequenceNumbers, long archivedCount,
        long failedCount, String health, String details) {}

record WalMonitorStatus(
        Instant checkedAt, long archivedCount, long failedCount,
        Instant lastArchivedAt, String lastArchivedWal,
        Instant lastFailedAt, String lastFailedWal,
        String archiveDirectory, String note) {}

@Repository
class WalMonitorRepository {
    private final JdbcTemplate jdbc;

    WalMonitorRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    PgArchiverStats readPgArchiverStats() {
        return jdbc.queryForObject("""
                SELECT archived_count,failed_count,last_archived_time,
                       last_archived_wal,last_failed_time,last_failed_wal
                FROM pg_stat_archiver
                """, (rs, row) -> new PgArchiverStats(
                rs.getLong("archived_count"),
                rs.getLong("failed_count"),
                instant(rs.getTimestamp("last_archived_time")),
                rs.getString("last_archived_wal"),
                instant(rs.getTimestamp("last_failed_time")),
                rs.getString("last_failed_wal")));
    }

    @Transactional
    long saveScan(String actor, long files, long invalid, long missing,
                  PgArchiverStats stats, String health, String details) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_wal_monitor_scans
                  (scanned_by,wal_files_found,invalid_files,missing_sequence_numbers,
                   archived_count,failed_count,last_archived_time,last_archived_wal,
                   last_failed_time,last_failed_wal,health,details)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, actor, files, invalid, missing,
                stats.archivedCount(), stats.failedCount(),
                timestamp(stats.lastArchivedAt()), stats.lastArchivedWal(),
                timestamp(stats.lastFailedAt()), stats.lastFailedWal(),
                health, details);
        if (id == null) throw new IllegalStateException("Could not save WAL scan.");
        return id;
    }

    List<WalScanResult> scans(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_wal_monitor_scans
                ORDER BY scanned_at DESC,id DESC LIMIT ?
                """, (rs, row) -> map(rs), limit);
    }

    WalScanResult scan(long id) {
        List<WalScanResult> rows = jdbc.query(
                "SELECT * FROM sb_wal_monitor_scans WHERE id=?",
                (rs, row) -> map(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private WalScanResult map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new WalScanResult(
                rs.getLong("id"), instant(rs.getTimestamp("scanned_at")),
                rs.getString("scanned_by"), rs.getLong("wal_files_found"),
                rs.getLong("invalid_files"), rs.getLong("missing_sequence_numbers"),
                rs.getLong("archived_count"), rs.getLong("failed_count"),
                rs.getString("health"), rs.getString("details"));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static Timestamp timestamp(Instant t) {
        return t == null ? null : Timestamp.from(t);
    }
}

@Service
class WalArchiveMonitoringService {
    private static final Pattern WAL_FILE = Pattern.compile("[0-9A-Fa-f]{24}");
    private final WalMonitorRepository repository;
    private final Path archiveRoot;

    WalArchiveMonitoringService(
            WalMonitorRepository repository,
            @Value("${backup.wal.archive-directory}") String directory) {
        this.repository = repository;
        this.archiveRoot = Path.of(directory).toAbsolutePath().normalize();
    }

    WalMonitorStatus status() {
        PgArchiverStats stats = readStats();
        return new WalMonitorStatus(Instant.now(), stats.archivedCount(),
                stats.failedCount(), stats.lastArchivedAt(), stats.lastArchivedWal(),
                stats.lastFailedAt(), stats.lastFailedWal(),
                archiveRoot.toString(),
                "Counters are PostgreSQL cumulative statistics since the last reset.");
    }

    WalScanResult scan(String actor) {
        PgArchiverStats stats = readStats();
        long files = 0;
        long invalid = 0;
        long missing = 0;
        String health;
        String details;

        try {
            Path root = archiveRoot.toRealPath();
            if (!Files.isDirectory(root)) throw new IOException("Archive path is not a directory.");

            List<String> names = new ArrayList<>();
            try (Stream<Path> stream = Files.list(root)) {
                for (Path path : stream.toList()) {
                    if (!Files.isRegularFile(path)) continue;
                    String name = path.getFileName().toString();
                    if (name.equals("wal-archive.manifest")) continue;
                    if (WAL_FILE.matcher(name).matches()) {
                        names.add(name.toUpperCase(Locale.ROOT));
                    } else {
                        invalid++;
                    }
                }
            }
            files = names.size();

            Path manifest = root.resolve("wal-archive.manifest");
            if (Files.isRegularFile(manifest)) {
                List<String> manifestNames = Files.readAllLines(manifest, StandardCharsets.UTF_8);
                for (String line : manifestNames) {
                    String name = line.trim();
                    if (name.isEmpty() || name.startsWith("#")) continue;
                    if (!WAL_FILE.matcher(name).matches()) invalid++;
                }
            }

            // Count gaps only within adjacent observed names sharing the same
            // timeline and log ID. Avoid claiming gaps across log boundaries.
            names.sort(Comparator.naturalOrder());
            for (int i = 1; i < names.size(); i++) {
                String previous = names.get(i - 1);
                String current = names.get(i);
                if (previous.substring(0, 16).equals(current.substring(0, 16))) {
                    long a = Long.parseLong(previous.substring(16), 16);
                    long b = Long.parseLong(current.substring(16), 16);
                    if (b > a + 1) missing += b - a - 1;
                }
            }

            if (invalid > 0 || missing > 0 || stats.failedCount() > 0) {
                health = "WARNING";
            } else {
                health = "OK";
            }
            details = "Directory scan found " + files + " valid-looking WAL segment "
                    + "files, " + invalid + " invalid/non-WAL files, and " + missing
                    + " apparent sequence gaps within matching timeline/log groups. "
                    + "These checks do not establish complete WAL continuity.";
        } catch (Exception e) {
            health = "ERROR";
            details = "Archive scan failed: " + e.getClass().getSimpleName()
                    + ": " + safe(e.getMessage());
        }

        long id = repository.saveScan(actor, files, invalid, missing,
                stats, health, details);
        return get(id);
    }

    List<WalScanResult> scans(int limit) {
        return repository.scans(Math.max(1, Math.min(limit, 100)));
    }

    WalScanResult get(long id) {
        WalScanResult result = repository.scan(id);
        if (result == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "WAL scan not found.");
        return result;
    }

    private PgArchiverStats readStats() {
        try {
            PgArchiverStats stats = repository.readPgArchiverStats();
            return stats == null ? new PgArchiverStats(0, 0, null, null, null, null) : stats;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Could not read pg_stat_archiver. Check PostgreSQL permissions and version.");
        }
    }

    private String safe(String value) {
        if (value == null) return "No additional details.";
        String cleaned = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return cleaned.substring(0, Math.min(cleaned.length(), 350));
    }
}

@RestController
@RequestMapping("/api/wal-monitor")
class WalArchiveMonitoringController {
    private final WalArchiveMonitoringService service;

    WalArchiveMonitoringController(WalArchiveMonitoringService service) {
        this.service = service;
    }

    @GetMapping("/status")
    WalMonitorStatus status() {
        return service.status();
    }

    @PostMapping("/scan")
    WalScanResult scan(org.springframework.security.core.Authentication auth) {
        return service.scan(auth.getName());
    }

    @GetMapping("/scans")
    List<WalScanResult> scans(@RequestParam(defaultValue = "25") int limit) {
        return service.scans(limit);
    }

    @GetMapping("/scans/{id}")
    WalScanResult get(@PathVariable long id) {
        return service.get(id);
    }
}

/*
 * Schema addition:
 *
 * CREATE TABLE IF NOT EXISTS sb_wal_monitor_scans (
 *   id BIGSERIAL PRIMARY KEY,
 *   scanned_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   scanned_by VARCHAR(80) NOT NULL,
 *   wal_files_found BIGINT NOT NULL,
 *   invalid_files BIGINT NOT NULL,
 *   missing_sequence_numbers BIGINT NOT NULL,
 *   archived_count BIGINT NOT NULL,
 *   failed_count BIGINT NOT NULL,
 *   last_archived_time TIMESTAMPTZ,
 *   last_archived_wal VARCHAR(24),
 *   last_failed_time TIMESTAMPTZ,
 *   last_failed_wal VARCHAR(24),
 *   health VARCHAR(12) NOT NULL CHECK (health IN ('OK','WARNING','ERROR')),
 *   details VARCHAR(1000) NOT NULL
 * );
 *
 * Operational setup:
 * 1. Apply the table schema and configure WAL_ARCHIVE_DIRECTORY.
 * 2. Ensure the application DB role can SELECT pg_stat_archiver.
 *    On supported PostgreSQL versions, grant pg_monitor or the narrowest
 *    appropriate monitoring privilege according to your security policy.
 * 3. Ensure archive files are named with PostgreSQL's 24-character WAL
 *    segment names; place optional wal-archive.manifest outside the segment set.
 * 4. Authenticate with an account from sb_users.
 * 5. GET /api/wal-monitor/status to inspect PostgreSQL archive counters.
 * 6. POST /api/wal-monitor/scan to persist a filesystem scan.
 * 7. GET /api/wal-monitor/scans to inspect scan history.
 *
 * Notes:
 * - pg_stat_archiver counters are cumulative and can be reset; compare deltas
 *   over time for alerting rather than interpreting them as a current failure rate.
 * - A filesystem filename scan cannot verify WAL contents or checksums.
 * - Apparent gaps are only checked within groups sharing the first 16 hex
 *   characters; timeline history files and log boundaries need separate logic.
 * - Do not delete WAL files based only on this monitor's output.
 */
