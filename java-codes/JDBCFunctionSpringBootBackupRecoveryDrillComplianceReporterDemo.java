/*
 * Program 229: Spring Boot PostgreSQL Backup Recovery Drill Compliance Reporter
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
 * Generates an on-demand compliance report using:
 *   - recovery drill outcomes and verification results;
 *   - evidence package review decisions;
 *   - checklist pass/fail/pending totals;
 *   - latest recorded RPO and RTO measurements;
 *   - configurable reporting window and transparent rule-based findings.
 *
 * This is a reporting tool, not a compliance certification. It does not
 * execute recovery tests, validate evidence files, or independently verify
 * operator-entered measurements. Reports are computed from the source tables
 * at request time and are not immutable signed attestations.
 *
 * APIs (HTTP Basic authentication):
 *   GET /api/recovery-drill-compliance/report?from=2026-01-01T00:00:00Z
 *       &to=2027-01-01T00:00:00Z&rpoTargetMinutes=60&rtoTargetMinutes=120
 *   GET /api/recovery-drill-compliance/drills/{drillId}
 *
 * Existing tables expected:
 *   sb_users(username,password_hash)
 *   sb_backup_recovery_drills
 *   sb_recovery_drill_checklist
 *   sb_recovery_drill_evidence
 *   sb_recovery_drill_evidence_submissions
 *   sb_recovery_drill_evidence_reviews
 *   sb_recovery_objective_measurements
 *
 * Apply all previous program schemas before running this program.
 */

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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryDrillComplianceReporterDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryDrillComplianceReporterDemo.class, args);
    }
}

@Configuration
class RecoveryComplianceSecurityConfiguration {
    @Bean
    UserDetailsService recoveryComplianceUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_COMPLIANCE_VIEWER").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryComplianceSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-drill-compliance/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record ComplianceFinding(String severity, String code, String description) {}

record DrillComplianceRow(long drillId, String drillName, String status,
                          Instant plannedStart, Instant actualStart, Instant actualEnd,
                          Boolean verificationPassed, long evidenceCount,
                          long checklistTotal, long checklistPassed,
                          long checklistFailed, long checklistPending,
                          String latestReviewDecision) {}

record ObjectiveCompliance(String objectiveType, BigDecimal targetMinutes,
                           BigDecimal measuredMinutes, boolean compliant,
                           String sourceReference, Instant measuredAt) {}

record RecoveryDrillComplianceReport(
        Instant generatedAt, Instant reportFrom, Instant reportTo,
        long totalDrills, long completedDrills, long failedDrills,
        long cancelledDrills, long overduePlannedDrills,
        long drillsWithPassedVerification, long drillsWithFailedVerification,
        long drillsWithApprovedEvidence, long drillsWithRejectedEvidence,
        long drillsWithoutEvidence, long checklistItems,
        long checklistPassed, long checklistFailed, long checklistPending,
        ObjectiveCompliance latestRpo, ObjectiveCompliance latestRto,
        BigDecimal rpoTargetMinutes, BigDecimal rtoTargetMinutes,
        int complianceScore, String complianceLabel,
        List<ComplianceFinding> findings, List<DrillComplianceRow> drillDetails) {}

@Repository
class RecoveryDrillComplianceRepository {
    private final JdbcTemplate jdbc;

    RecoveryDrillComplianceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<DrillComplianceRow> drillRows(Instant from, Instant to) {
        return jdbc.query("""
                SELECT d.id,d.drill_name,d.status,d.planned_start,d.actual_start,
                       d.actual_end,d.verification_passed,
                       COALESCE(ev.evidence_count,0) AS evidence_count,
                       COALESCE(cl.checklist_total,0) AS checklist_total,
                       COALESCE(cl.checklist_passed,0) AS checklist_passed,
                       COALESCE(cl.checklist_failed,0) AS checklist_failed,
                       COALESCE(cl.checklist_pending,0) AS checklist_pending,
                       rv.latest_decision
                FROM sb_backup_recovery_drills d
                LEFT JOIN (
                  SELECT drill_id,COUNT(*) AS evidence_count
                  FROM sb_recovery_drill_evidence GROUP BY drill_id
                ) ev ON ev.drill_id=d.id
                LEFT JOIN (
                  SELECT drill_id,COUNT(*) AS checklist_total,
                    COUNT(*) FILTER (WHERE result='PASS') AS checklist_passed,
                    COUNT(*) FILTER (WHERE result='FAIL') AS checklist_failed,
                    COUNT(*) FILTER (WHERE result IN ('PENDING','NOT_APPLICABLE'))
                      AS checklist_pending
                  FROM sb_recovery_drill_checklist GROUP BY drill_id
                ) cl ON cl.drill_id=d.id
                LEFT JOIN (
                  SELECT DISTINCT ON (drill_id) drill_id,decision AS latest_decision
                  FROM sb_recovery_drill_evidence_reviews
                  ORDER BY drill_id,reviewed_at DESC,id DESC
                ) rv ON rv.drill_id=d.id
                WHERE d.planned_start >= ? AND d.planned_start < ?
                ORDER BY d.planned_start,d.id
                """, (rs, row) -> new DrillComplianceRow(
                rs.getLong("id"), rs.getString("drill_name"), rs.getString("status"),
                instant(rs.getTimestamp("planned_start")),
                instant(rs.getTimestamp("actual_start")),
                instant(rs.getTimestamp("actual_end")),
                (Boolean) rs.getObject("verification_passed"),
                rs.getLong("evidence_count"), rs.getLong("checklist_total"),
                rs.getLong("checklist_passed"), rs.getLong("checklist_failed"),
                rs.getLong("checklist_pending"), rs.getString("latest_decision")),
                Timestamp.from(from), Timestamp.from(to));
    }

    ObjectiveCompliance latestObjective(String type) {
        List<ObjectiveCompliance> rows = jdbc.query("""
                SELECT objective_type,target_minutes,measured_minutes,compliant,
                       source_reference,measured_at
                FROM sb_recovery_objective_measurements
                WHERE objective_type=?
                ORDER BY measured_at DESC,id DESC LIMIT 1
                """, (rs, row) -> new ObjectiveCompliance(
                rs.getString("objective_type"), rs.getBigDecimal("target_minutes"),
                rs.getBigDecimal("measured_minutes"), rs.getBoolean("compliant"),
                rs.getString("source_reference"),
                instant(rs.getTimestamp("measured_at"))), type);
        return rows.isEmpty() ? null : rows.get(0);
    }

    DrillComplianceRow drillRow(long drillId) {
        List<DrillComplianceRow> rows = drillRowsForId(drillId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<DrillComplianceRow> drillRowsForId(long drillId) {
        return jdbc.query("""
                SELECT d.id,d.drill_name,d.status,d.planned_start,d.actual_start,
                       d.actual_end,d.verification_passed,
                       (SELECT COUNT(*) FROM sb_recovery_drill_evidence e
                        WHERE e.drill_id=d.id) AS evidence_count,
                       (SELECT COUNT(*) FROM sb_recovery_drill_checklist c
                        WHERE c.drill_id=d.id) AS checklist_total,
                       (SELECT COUNT(*) FROM sb_recovery_drill_checklist c
                        WHERE c.drill_id=d.id AND c.result='PASS') AS checklist_passed,
                       (SELECT COUNT(*) FROM sb_recovery_drill_checklist c
                        WHERE c.drill_id=d.id AND c.result='FAIL') AS checklist_failed,
                       (SELECT COUNT(*) FROM sb_recovery_drill_checklist c
                        WHERE c.drill_id=d.id
                          AND c.result IN ('PENDING','NOT_APPLICABLE')) AS checklist_pending,
                       (SELECT r.decision FROM sb_recovery_drill_evidence_reviews r
                        WHERE r.drill_id=d.id
                        ORDER BY r.reviewed_at DESC,r.id DESC LIMIT 1) AS latest_decision
                FROM sb_backup_recovery_drills d WHERE d.id=?
                """, (rs, row) -> new DrillComplianceRow(
                rs.getLong("id"), rs.getString("drill_name"), rs.getString("status"),
                instant(rs.getTimestamp("planned_start")),
                instant(rs.getTimestamp("actual_start")),
                instant(rs.getTimestamp("actual_end")),
                (Boolean) rs.getObject("verification_passed"),
                rs.getLong("evidence_count"), rs.getLong("checklist_total"),
                rs.getLong("checklist_passed"), rs.getLong("checklist_failed"),
                rs.getLong("checklist_pending"), rs.getString("latest_decision")),
                drillId);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}

@Service
class RecoveryDrillComplianceService {
    private final RecoveryDrillComplianceRepository repository;

    RecoveryDrillComplianceService(RecoveryDrillComplianceRepository repository) {
        this.repository = repository;
    }

    RecoveryDrillComplianceReport report(Instant from, Instant to,
            BigDecimal rpoTarget, BigDecimal rtoTarget) {
        if (from == null || to == null || !to.isAfter(from)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Report end must be later than report start.");
        }
        if (from.isAfter(Instant.now()) || to.isAfter(Instant.now().plusSeconds(86400))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Report window cannot be in the future.");
        }
        validateTarget(rpoTarget, "RPO");
        validateTarget(rtoTarget, "RTO");

        List<DrillComplianceRow> rows = repository.drillRows(from, to);
        ObjectiveCompliance rpo = repository.latestObjective("RPO");
        ObjectiveCompliance rto = repository.latestObjective("RTO");
        long total = rows.size();
        long completed = count(rows, "COMPLETED");
        long failed = count(rows, "FAILED");
        long cancelled = count(rows, "CANCELLED");
        long overdue = rows.stream().filter(r -> "PLANNED".equals(r.status())
                && r.plannedStart() != null && r.plannedStart().isBefore(Instant.now())).count();
        long verificationPassed = rows.stream()
                .filter(r -> Boolean.TRUE.equals(r.verificationPassed())).count();
        long verificationFailed = rows.stream()
                .filter(r -> Boolean.FALSE.equals(r.verificationPassed())).count();
        long approved = rows.stream()
                .filter(r -> "APPROVE".equals(r.latestReviewDecision())).count();
        long rejected = rows.stream()
                .filter(r -> "REJECT".equals(r.latestReviewDecision())).count();
        long noEvidence = rows.stream().filter(r -> r.evidenceCount() == 0).count();
        long checklistTotal = rows.stream().mapToLong(DrillComplianceRow::checklistTotal).sum();
        long checklistPassed = rows.stream().mapToLong(DrillComplianceRow::checklistPassed).sum();
        long checklistFailed = rows.stream().mapToLong(DrillComplianceRow::checklistFailed).sum();
        long checklistPending = rows.stream().mapToLong(DrillComplianceRow::checklistPending).sum();

        List<ComplianceFinding> findings = new ArrayList<>();
        if (total == 0) add(findings, "MEDIUM", "NO_DRILLS_IN_WINDOW",
                "No recovery drills were scheduled in the selected reporting window.");
        if (failed > 0) add(findings, "HIGH", "DRILLS_FAILED",
                failed + " recovery drill(s) failed.");
        if (overdue > 0) add(findings, "HIGH", "DRILLS_OVERDUE",
                overdue + " planned drill(s) have passed their planned start time.");
        if (verificationFailed > 0) add(findings, "CRITICAL", "VERIFICATION_FAILED",
                verificationFailed + " drill(s) have recorded failed verification.");
        if (noEvidence > 0) add(findings, "HIGH", "EVIDENCE_MISSING",
                noEvidence + " drill(s) have no registered evidence references.");
        if (rejected > 0) add(findings, "HIGH", "EVIDENCE_REJECTED",
                rejected + " drill(s) have a latest rejected evidence review.");
        if (checklistFailed > 0) add(findings, "HIGH", "CHECKLIST_FAILURES",
                checklistFailed + " checklist item(s) are marked FAIL.");
        if (checklistPending > 0) add(findings, "MEDIUM", "CHECKLIST_INCOMPLETE",
                checklistPending + " checklist item(s) are pending or not applicable.");
        if (rpo == null) add(findings, "MEDIUM", "RPO_MEASUREMENT_MISSING",
                "No RPO measurement has been recorded.");
        else if (rpo.measuredMinutes().compareTo(rpoTarget) > 0) {
            add(findings, "HIGH", "RPO_TARGET_MISSED",
                    "Latest recorded RPO exceeds the report target.");
        }
        if (rto == null) add(findings, "MEDIUM", "RTO_MEASUREMENT_MISSING",
                "No RTO measurement has been recorded.");
        else if (rto.measuredMinutes().compareTo(rtoTarget) > 0) {
            add(findings, "HIGH", "RTO_TARGET_MISSED",
                    "Latest recorded RTO exceeds the report target.");
        }

        int score = 100;
        if (total == 0) score -= 20;
        if (failed > 0) score -= (int) Math.min(25, failed * 5);
        if (overdue > 0) score -= (int) Math.min(20, overdue * 5);
        if (verificationFailed > 0) score -= (int) Math.min(30, verificationFailed * 10);
        if (noEvidence > 0) score -= (int) Math.min(20, noEvidence * 3);
        if (rejected > 0) score -= (int) Math.min(15, rejected * 5);
        if (checklistFailed > 0) score -= (int) Math.min(20, checklistFailed * 2);
        if (checklistPending > 0) score -= (int) Math.min(10, checklistPending);
        if (rpo == null || rpo.measuredMinutes().compareTo(rpoTarget) > 0) score -= 10;
        if (rto == null || rto.measuredMinutes().compareTo(rtoTarget) > 0) score -= 10;
        score = Math.max(0, score);

        String label = score >= 85 ? "MEETS_CONFIGURED_CHECKS"
                : score >= 65 ? "PARTIAL_COMPLIANCE" : "COMPLIANCE_GAPS";
        return new RecoveryDrillComplianceReport(Instant.now(), from, to,
                total, completed, failed, cancelled, overdue, verificationPassed,
                verificationFailed, approved, rejected, noEvidence, checklistTotal,
                checklistPassed, checklistFailed, checklistPending, rpo, rto,
                rpoTarget, rtoTarget, score, label, findings, rows);
    }

    DrillComplianceRow drill(long drillId) {
        DrillComplianceRow row = repository.drillRow(drillId);
        if (row == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Recovery drill not found.");
        return row;
    }

    private static long count(List<DrillComplianceRow> rows, String status) {
        return rows.stream().filter(r -> status.equals(r.status())).count();
    }

    private static void add(List<ComplianceFinding> findings, String severity,
                            String code, String description) {
        findings.add(new ComplianceFinding(severity, code, description));
    }

    private static void validateTarget(BigDecimal target, String name) {
        if (target == null || target.signum() <= 0
                || target.compareTo(new BigDecimal("1000000")) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    name + " target must be greater than zero and at most 1,000,000 minutes.");
        }
    }
}

@RestController
@RequestMapping("/api/recovery-drill-compliance")
class RecoveryDrillComplianceController {
    private final RecoveryDrillComplianceService service;

    RecoveryDrillComplianceController(RecoveryDrillComplianceService service) {
        this.service = service;
    }

    @GetMapping("/report")
    RecoveryDrillComplianceReport report(
            @RequestParam Instant from,
            @RequestParam Instant to,
            @RequestParam(defaultValue = "60") BigDecimal rpoTargetMinutes,
            @RequestParam(defaultValue = "120") BigDecimal rtoTargetMinutes) {
        return service.report(from, to, rpoTargetMinutes, rtoTargetMinutes);
    }

    @GetMapping("/drills/{drillId}")
    DrillComplianceRow drill(@PathVariable long drillId) {
        return service.drill(drillId);
    }
}

/*
 * Example:
 * GET /api/recovery-drill-compliance/report
 *   ?from=2026-01-01T00:00:00Z
 *   &to=2027-01-01T00:00:00Z
 *   &rpoTargetMinutes=60
 *   &rtoTargetMinutes=120
 *
 * Operational considerations:
 * - This demo evaluates the latest RPO/RTO measurement overall, not only
 *   measurements whose timestamps fall inside the requested drill window.
 * - Checklist NOT_APPLICABLE is included in the pending/not-passed count;
 *   change the policy if formally approved N/A items should be excluded.
 * - A rejected latest review is a finding even if an older submission passed.
 * - The score is a heuristic with fixed deductions, not a statutory standard.
 * - Add report snapshotting, digital signatures, pagination, tenant isolation,
 *   role-based reviewer controls, and automated tests before production use.
 */
