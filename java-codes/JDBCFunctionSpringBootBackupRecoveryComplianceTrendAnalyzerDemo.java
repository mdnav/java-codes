/*
 * Program 231: Spring Boot PostgreSQL Backup Recovery Compliance Trend Analyzer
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
 * Analyzes historical snapshots created by Program 230:
 *   - score and label trends over a selected time window;
 *   - period-over-period score changes;
 *   - recurring findings based on finding codes;
 *   - latest versus earliest snapshot comparison;
 *   - simple trend direction and report coverage.
 *
 * This is descriptive analytics, not a compliance certification or prediction.
 * It only analyzes stored snapshots; it does not rerun source compliance checks.
 *
 * APIs (HTTP Basic authentication):
 *   GET /api/recovery-compliance-trends?from=2026-01-01T00:00:00Z
 *       &to=2027-01-01T00:00:00Z&limit=100
 *   GET /api/recovery-compliance-trends/recurring-findings?from=...
 *       &to=...&minOccurrences=2
 *   GET /api/recovery-compliance-trends/compare?firstId=1&secondId=2
 *
 * Existing tables expected:
 *   sb_users(username,password_hash)
 *   sb_recovery_compliance_snapshots (Program 230)
 *   sb_recovery_compliance_audit (Program 230)
 *
 * Apply Program 230's schema before running this application.
 */

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryComplianceTrendAnalyzerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryComplianceTrendAnalyzerDemo.class, args);
    }
}

@Configuration
class RecoveryComplianceTrendSecurityConfiguration {
    @Bean
    UserDetailsService recoveryTrendUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_COMPLIANCE_ANALYST").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryTrendSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-compliance-trends/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record TrendSnapshotPoint(long snapshotId, Instant generatedAt,
                          Instant reportFrom, Instant reportTo,
                          int score, String label,
                          long totalDrills, long failedDrills,
                          long overdueDrills, long verificationFailures,
                          long missingEvidenceDrills, String findingsJson) {}

record RecurringFinding(String code, String description,
                        long occurrences, Instant firstSeen,
                        Instant lastSeen, List<Long> snapshotIds) {}

record ComplianceTrendReport(Instant generatedAt, Instant from, Instant to,
                              long snapshotCount, Integer firstScore,
                              Integer latestScore, Integer scoreChange,
                              String trendDirection, String firstLabel,
                              String latestLabel, List<TrendSnapshotPoint> points,
                              List<RecurringFinding> recurringFindings) {}

record SnapshotPeriodComparison(long firstSnapshotId, long secondSnapshotId,
                                int scoreChange, String firstLabel,
                                String secondLabel, List<String> changes) {}

@Repository
class RecoveryComplianceTrendRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    RecoveryComplianceTrendRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    List<TrendSnapshotPoint> snapshots(Instant from, Instant to, int limit) {
        return jdbc.query("""
                SELECT id,generated_at,report_from,report_to,score,label,
                       total_drills,failed_drills,overdue_drills,
                       verification_failures,missing_evidence_drills,findings_json::text
                FROM sb_recovery_compliance_snapshots
                WHERE generated_at >= ? AND generated_at < ?
                ORDER BY generated_at ASC,id ASC
                LIMIT ?
                """, (rs, row) -> new TrendSnapshotPoint(
                rs.getLong("id"), rs.getTimestamp("generated_at").toInstant(),
                rs.getTimestamp("report_from").toInstant(),
                rs.getTimestamp("report_to").toInstant(), rs.getInt("score"),
                rs.getString("label"), rs.getLong("total_drills"),
                rs.getLong("failed_drills"), rs.getLong("overdue_drills"),
                rs.getLong("verification_failures"),
                rs.getLong("missing_evidence_drills"),
                rs.getString("findings_json")),
                Timestamp.from(from), Timestamp.from(to), limit);
    }

    TrendSnapshotPoint snapshot(long id) {
        List<TrendSnapshotPoint> rows = jdbc.query("""
                SELECT id,generated_at,report_from,report_to,score,label,
                       total_drills,failed_drills,overdue_drills,
                       verification_failures,missing_evidence_drills,findings_json::text
                FROM sb_recovery_compliance_snapshots WHERE id=?
                """, (rs, row) -> new TrendSnapshotPoint(
                rs.getLong("id"), rs.getTimestamp("generated_at").toInstant(),
                rs.getTimestamp("report_from").toInstant(),
                rs.getTimestamp("report_to").toInstant(), rs.getInt("score"),
                rs.getString("label"), rs.getLong("total_drills"),
                rs.getLong("failed_drills"), rs.getLong("overdue_drills"),
                rs.getLong("verification_failures"),
                rs.getLong("missing_evidence_drills"),
                rs.getString("findings_json")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<Map<String, Object>> recurringFindingRows(Instant from, Instant to,
                                                    int limit) {
        List<TrendSnapshotPoint> points = snapshots(from, to, limit);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TrendSnapshotPoint point : points) {
            try {
                List<Map<String, Object>> findings = objectMapper.readValue(
                        point.findingsJson(),
                        new TypeReference<List<Map<String, Object>>>() {});
                for (Map<String, Object> finding : findings) {
                    String code = String.valueOf(finding.getOrDefault("code", "UNSPECIFIED"));
                    String description = String.valueOf(
                            finding.getOrDefault("description", ""));
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("code", code);
                    item.put("description", description);
                    item.put("snapshotId", point.snapshotId());
                    item.put("generatedAt", point.generatedAt());
                    rows.add(item);
                }
            } catch (Exception e) {
                throw new IllegalStateException(
                        "Could not parse findings for snapshot " + point.snapshotId(), e);
            }
        }
        return rows;
    }
}

@Service
class RecoveryComplianceTrendService {
    private final RecoveryComplianceTrendRepository repository;

    RecoveryComplianceTrendService(RecoveryComplianceTrendRepository repository) {
        this.repository = repository;
    }

    ComplianceTrendReport report(Instant from, Instant to, int limit) {
        validateWindow(from, to);
        int boundedLimit = Math.max(1, Math.min(limit, 500));
        List<TrendSnapshotPoint> points =
                repository.snapshots(from, to, boundedLimit);
        List<RecurringFinding> recurring =
                recurringFindings(from, to, 1, boundedLimit);

        Integer firstScore = points.isEmpty() ? null : points.get(0).score();
        Integer latestScore = points.isEmpty() ? null
                : points.get(points.size() - 1).score();
        Integer change = firstScore == null ? null : latestScore - firstScore;
        String direction = change == null ? "NO_DATA"
                : change > 0 ? "IMPROVING"
                : change < 0 ? "DECLINING" : "STABLE";

        return new ComplianceTrendReport(Instant.now(), from, to, points.size(),
                firstScore, latestScore, change, direction,
                points.isEmpty() ? null : points.get(0).label(),
                points.isEmpty() ? null : points.get(points.size() - 1).label(),
                points, recurring);
    }

    List<RecurringFinding> recurringFindings(Instant from, Instant to,
                                              int minOccurrences, int limit) {
        validateWindow(from, to);
        if (minOccurrences < 1 || minOccurrences > 500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "minOccurrences must be between 1 and 500.");
        }
        List<Map<String, Object>> rows = repository.recurringFindingRows(
                from, to, Math.max(1, Math.min(limit, 500)));

        Map<String, FindingAccumulator> grouped = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String code = String.valueOf(row.get("code"));
            String description = String.valueOf(row.get("description"));
            long snapshotId = ((Number) row.get("snapshotId")).longValue();
            Instant at = (Instant) row.get("generatedAt");
            FindingAccumulator accumulator = grouped.computeIfAbsent(code,
                    ignored -> new FindingAccumulator(description));
            accumulator.add(snapshotId, at);
        }

        List<RecurringFinding> result = new ArrayList<>();
        grouped.forEach((code, accumulator) -> {
            if (accumulator.count >= minOccurrences) {
                result.add(new RecurringFinding(code, accumulator.description,
                        accumulator.count, accumulator.first, accumulator.last,
                        List.copyOf(accumulator.snapshotIds)));
            }
        });
        result.sort((a, b) -> Long.compare(b.occurrences(), a.occurrences()));
        return result;
    }

    SnapshotPeriodComparison compare(long firstId, long secondId) {
        TrendSnapshotPoint first = require(firstId);
        TrendSnapshotPoint second = require(secondId);
        List<String> changes = new ArrayList<>();
        int scoreChange = second.score() - first.score();
        if (scoreChange != 0) {
            changes.add("Score changed by " + scoreChange + " points.");
        }
        if (!first.label().equals(second.label())) {
            changes.add("Label changed from " + first.label()
                    + " to " + second.label() + ".");
        }
        if (first.failedDrills() != second.failedDrills()) {
            changes.add("Failed drill count changed from " + first.failedDrills()
                    + " to " + second.failedDrills() + ".");
        }
        if (first.overdueDrills() != second.overdueDrills()) {
            changes.add("Overdue drill count changed from " + first.overdueDrills()
                    + " to " + second.overdueDrills() + ".");
        }
        if (first.verificationFailures() != second.verificationFailures()) {
            changes.add("Verification failures changed from "
                    + first.verificationFailures() + " to "
                    + second.verificationFailures() + ".");
        }
        if (first.missingEvidenceDrills() != second.missingEvidenceDrills()) {
            changes.add("Missing-evidence drill count changed from "
                    + first.missingEvidenceDrills() + " to "
                    + second.missingEvidenceDrills() + ".");
        }
        if (!first.findingsJson().equals(second.findingsJson())) {
            changes.add("Finding payload changed.");
        }
        if (changes.isEmpty()) changes.add("No tracked differences detected.");
        return new SnapshotPeriodComparison(firstId, secondId, scoreChange,
                first.label(), second.label(), changes);
    }

    private TrendSnapshotPoint require(long id) {
        TrendSnapshotPoint point = repository.snapshot(id);
        if (point == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Compliance snapshot not found: " + id);
        return point;
    }

    private static void validateWindow(Instant from, Instant to) {
        if (from == null || to == null || !to.isAfter(from)
                || to.isAfter(Instant.now().plusSeconds(86400))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Provide a valid time window ending no later than tomorrow.");
        }
    }

    private static final class FindingAccumulator {
        private final String description;
        private long count;
        private Instant first;
        private Instant last;
        private final List<Long> snapshotIds = new ArrayList<>();

        private FindingAccumulator(String description) {
            this.description = description;
        }

        private void add(long snapshotId, Instant at) {
            count++;
            if (first == null || at.isBefore(first)) first = at;
            if (last == null || at.isAfter(last)) last = at;
            snapshotIds.add(snapshotId);
        }
    }
}

@RestController
@RequestMapping("/api/recovery-compliance-trends")
class RecoveryComplianceTrendController {
    private final RecoveryComplianceTrendService service;

    RecoveryComplianceTrendController(RecoveryComplianceTrendService service) {
        this.service = service;
    }

    @GetMapping
    ComplianceTrendReport report(@RequestParam Instant from,
            @RequestParam Instant to,
            @RequestParam(defaultValue = "100") int limit) {
        return service.report(from, to, limit);
    }

    @GetMapping("/recurring-findings")
    List<RecurringFinding> recurringFindings(@RequestParam Instant from,
            @RequestParam Instant to,
            @RequestParam(defaultValue = "2") int minOccurrences,
            @RequestParam(defaultValue = "200") int limit) {
        return service.recurringFindings(from, to, minOccurrences, limit);
    }

    @GetMapping("/compare")
    SnapshotPeriodComparison compare(@RequestParam long firstId,
            @RequestParam long secondId) {
        return service.compare(firstId, secondId);
    }
}

/*
 * No new tables are required. Program 230's table must contain:
 *   id, generated_at, report_from, report_to, score, label,
 *   total_drills, failed_drills, overdue_drills, verification_failures,
 *   missing_evidence_drills, findings_json JSONB.
 *
 * Example:
 * GET /api/recovery-compliance-trends
 *   ?from=2026-01-01T00:00:00Z
 *   &to=2027-01-01T00:00:00Z
 *   &limit=100
 *
 * Interpretation notes:
 * - Trend direction compares only the first and last returned snapshot scores.
 * - A positive score change is labelled IMPROVING because the snapshot score
 *   is designed so higher values indicate fewer configured findings.
 * - Recurring findings count occurrences across snapshots, not distinct
 *   underlying incidents. Frequent snapshots can therefore repeat one issue.
 * - Snapshot limit is applied before finding aggregation; large windows may
 *   need pagination or SQL-side JSON aggregation.
 * - Report generation cadence and consistent report windows matter when
 *   comparing scores over time.
 * - Add authorization roles, tenant scoping, audit events for analytics access,
 *   integration tests, and stable finding-code contracts before production.
 */
