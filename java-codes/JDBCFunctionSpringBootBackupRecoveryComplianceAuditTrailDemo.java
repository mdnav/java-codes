/*
 * Program 230: Spring Boot PostgreSQL Backup Recovery Compliance Audit Trail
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
 * Purpose:
 *   - capture immutable-by-application compliance report snapshots;
 *   - persist report parameters, score, label, and findings as JSON;
 *   - record append-only audit events for snapshot creation and access;
 *   - compare two snapshots to identify score, label, and finding changes;
 *   - list snapshots with bounded pagination.
 *
 * This is an audit-history demonstration, not a certification system.
 * Database administrators can still alter records unless database permissions,
 * external immutable storage, and cryptographic signing are configured.
 *
 * APIs (HTTP Basic authentication):
 *   POST /api/recovery-compliance-audit/snapshots
 *   GET  /api/recovery-compliance-audit/snapshots?limit=50
 *   GET  /api/recovery-compliance-audit/snapshots/{id}
 *   GET  /api/recovery-compliance-audit/snapshots/{id}/audit
 *   GET  /api/recovery-compliance-audit/compare?firstId=1&secondId=2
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
 * This program creates its own snapshot and audit tables. It calculates
 * snapshot metrics directly using the existing source tables, avoiding
 * dependence on the prior reporter's Java classes.
 */

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.EmptyResultDataAccessException;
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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryComplianceAuditTrailDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryComplianceAuditTrailDemo.class, args);
    }
}

@Configuration
class RecoveryComplianceAuditSecurityConfiguration {
    @Bean
    UserDetailsService recoveryAuditUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_COMPLIANCE_AUDITOR").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryAuditSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-compliance-audit/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record CreateComplianceSnapshotRequest(Instant from, Instant to,
                                       BigDecimal rpoTargetMinutes,
                                       BigDecimal rtoTargetMinutes) {}

record ComplianceSnapshot(long id, Instant generatedAt, Instant reportFrom,
                          Instant reportTo, BigDecimal rpoTargetMinutes,
                          BigDecimal rtoTargetMinutes, long totalDrills,
                          long completedDrills, long failedDrills,
                          long overdueDrills, long verificationFailures,
                          long missingEvidenceDrills, long checklistFailures,
                          long checklistPending, BigDecimal measuredRpoMinutes,
                          BigDecimal measuredRtoMinutes, int score,
                          String label, String findingsJson, String createdBy) {}

record ComplianceAuditEvent(long id, long snapshotId, String eventType,
                            String actor, String details, Instant occurredAt) {}

record ComplianceSnapshotComparison(long firstSnapshotId, long secondSnapshotId,
                                    int scoreChange, String firstLabel,
                                    String secondLabel, List<String> changes) {}

record ComplianceSnapshotSummary(long totalDrills, long completedDrills,
                                 long failedDrills, long overdueDrills,
                                 long verificationFailures, long missingEvidenceDrills,
                                 long checklistFailures, long checklistPending,
                                 BigDecimal measuredRpoMinutes,
                                 BigDecimal measuredRtoMinutes,
                                 int score, String label, List<String> findings) {}

@Repository
class RecoveryComplianceAuditRepository {
    private final JdbcTemplate jdbc;

    RecoveryComplianceAuditRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    ComplianceSnapshot saveSnapshot(ComplianceSnapshotSummary summary,
            Instant from, Instant to, BigDecimal rpoTarget, BigDecimal rtoTarget,
            String findingsJson, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_compliance_snapshots
                  (report_from,report_to,rpo_target_minutes,rto_target_minutes,
                   total_drills,completed_drills,failed_drills,overdue_drills,
                   verification_failures,missing_evidence_drills,checklist_failures,
                   checklist_pending,measured_rpo_minutes,measured_rto_minutes,
                   score,label,findings_json,created_by)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?) RETURNING id
                """, Long.class, Timestamp.from(from), Timestamp.from(to),
                rpoTarget, rtoTarget, summary.totalDrills(), summary.completedDrills(),
                summary.failedDrills(), summary.overdueDrills(),
                summary.verificationFailures(), summary.missingEvidenceDrills(),
                summary.checklistFailures(), summary.checklistPending(),
                summary.measuredRpoMinutes(), summary.measuredRtoMinutes(),
                summary.score(), summary.label(), findingsJson, actor);
        if (id == null) throw new IllegalStateException("Snapshot insert failed.");
        audit(id, "SNAPSHOT_CREATED", actor,
                "Compliance report snapshot created.");
        return find(id);
    }

    ComplianceSnapshot find(long id) {
        try {
            return jdbc.queryForObject("""
                    SELECT * FROM sb_recovery_compliance_snapshots WHERE id=?
                    """, (rs, row) -> mapSnapshot(rs), id);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    List<ComplianceSnapshot> list(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_compliance_snapshots
                ORDER BY generated_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapSnapshot(rs), limit);
    }

    @Transactional
    void audit(long snapshotId, String eventType, String actor, String details) {
        jdbc.update("""
                INSERT INTO sb_recovery_compliance_audit
                  (snapshot_id,event_type,actor,details)
                VALUES (?,?,?,?)
                """, snapshotId, eventType, actor, details);
    }

    List<ComplianceAuditEvent> auditForSnapshot(long snapshotId) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_compliance_audit
                WHERE snapshot_id=? ORDER BY occurred_at,id
                """, (rs, row) -> new ComplianceAuditEvent(
                rs.getLong("id"), rs.getLong("snapshot_id"),
                rs.getString("event_type"), rs.getString("actor"),
                rs.getString("details"), rs.getTimestamp("occurred_at").toInstant()),
                snapshotId);
    }

    private ComplianceSnapshot mapSnapshot(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new ComplianceSnapshot(
                rs.getLong("id"), rs.getTimestamp("generated_at").toInstant(),
                rs.getTimestamp("report_from").toInstant(),
                rs.getTimestamp("report_to").toInstant(),
                rs.getBigDecimal("rpo_target_minutes"),
                rs.getBigDecimal("rto_target_minutes"),
                rs.getLong("total_drills"), rs.getLong("completed_drills"),
                rs.getLong("failed_drills"), rs.getLong("overdue_drills"),
                rs.getLong("verification_failures"),
                rs.getLong("missing_evidence_drills"),
                rs.getLong("checklist_failures"), rs.getLong("checklist_pending"),
                rs.getBigDecimal("measured_rpo_minutes"),
                rs.getBigDecimal("measured_rto_minutes"),
                rs.getInt("score"), rs.getString("label"),
                rs.getString("findings_json"), rs.getString("created_by"));
    }
}

@Repository
class RecoveryComplianceSnapshotMetricsRepository {
    private final JdbcTemplate jdbc;

    RecoveryComplianceSnapshotMetricsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    ComplianceSnapshotSummary calculate(Instant from, Instant to,
            BigDecimal rpoTarget, BigDecimal rtoTarget) {
        Map<String, Object> drill = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                  COUNT(*) FILTER (WHERE status='COMPLETED') AS completed,
                  COUNT(*) FILTER (WHERE status='FAILED') AS failed,
                  COUNT(*) FILTER (WHERE status='PLANNED'
                    AND planned_start < CURRENT_TIMESTAMP) AS overdue
                FROM sb_backup_recovery_drills
                WHERE planned_start >= ? AND planned_start < ?
                """, Timestamp.from(from), Timestamp.from(to));

        Map<String, Object> checks = jdbc.queryForMap("""
                SELECT
                  COUNT(*) FILTER (WHERE result='FAIL') AS failed,
                  COUNT(*) FILTER (WHERE result IN ('PENDING','NOT_APPLICABLE')) AS pending
                FROM sb_recovery_drill_checklist c
                JOIN sb_backup_recovery_drills d ON d.id=c.drill_id
                WHERE d.planned_start >= ? AND d.planned_start < ?
                """, Timestamp.from(from), Timestamp.from(to));

        Map<String, Object> evidence = jdbc.queryForMap("""
                SELECT
                  COUNT(*) FILTER (WHERE COALESCE(e.evidence_count,0)=0) AS missing
                FROM sb_backup_recovery_drills d
                LEFT JOIN (
                  SELECT drill_id,COUNT(*) AS evidence_count
                  FROM sb_recovery_drill_evidence GROUP BY drill_id
                ) e ON e.drill_id=d.id
                WHERE d.planned_start >= ? AND d.planned_start < ?
                """, Timestamp.from(from), Timestamp.from(to));

        Map<String, Object> verification = jdbc.queryForMap("""
                SELECT COUNT(*) AS failures
                FROM sb_backup_recovery_drills
                WHERE planned_start >= ? AND planned_start < ?
                  AND verification_passed=FALSE
                """, Timestamp.from(from), Timestamp.from(to));

        BigDecimal rpo = latestObjective("RPO");
        BigDecimal rto = latestObjective("RTO");
        long total = number(drill.get("total"));
        long completed = number(drill.get("completed"));
        long failed = number(drill.get("failed"));
        long overdue = number(drill.get("overdue"));
        long verificationFailures = number(verification.get("failures"));
        long missingEvidence = number(evidence.get("missing"));
        long checklistFailures = number(checks.get("failed"));
        long checklistPending = number(checks.get("pending"));

        List<String> findings = new ArrayList<>();
        if (total == 0) findings.add("No drills found in report window.");
        if (failed > 0) findings.add(failed + " drill(s) failed.");
        if (overdue > 0) findings.add(overdue + " drill(s) overdue.");
        if (verificationFailures > 0) findings.add(
                verificationFailures + " verification failure(s).");
        if (missingEvidence > 0) findings.add(
                missingEvidence + " drill(s) without evidence.");
        if (checklistFailures > 0) findings.add(
                checklistFailures + " failed checklist item(s).");
        if (checklistPending > 0) findings.add(
                checklistPending + " pending or not-applicable checklist item(s).");
        if (rpo == null) findings.add("No RPO measurement available.");
        else if (rpo.compareTo(rpoTarget) > 0) findings.add("RPO target exceeded.");
        if (rto == null) findings.add("No RTO measurement available.");
        else if (rto.compareTo(rtoTarget) > 0) findings.add("RTO target exceeded.");

        int score = 100;
        if (total == 0) score -= 20;
        score -= (int) Math.min(25, failed * 5);
        score -= (int) Math.min(20, overdue * 5);
        score -= (int) Math.min(30, verificationFailures * 10);
        score -= (int) Math.min(20, missingEvidence * 3);
        score -= (int) Math.min(20, checklistFailures * 2);
        score -= (int) Math.min(10, checklistPending);
        if (rpo == null || rpo.compareTo(rpoTarget) > 0) score -= 10;
        if (rto == null || rto.compareTo(rtoTarget) > 0) score -= 10;
        score = Math.max(0, score);
        String label = score >= 85 ? "MEETS_CONFIGURED_CHECKS"
                : score >= 65 ? "PARTIAL_COMPLIANCE" : "COMPLIANCE_GAPS";

        return new ComplianceSnapshotSummary(total, completed, failed, overdue,
                verificationFailures, missingEvidence, checklistFailures,
                checklistPending, rpo, rto, score, label, findings);
    }

    private BigDecimal latestObjective(String type) {
        List<BigDecimal> values = jdbc.query("""
                SELECT measured_minutes
                FROM sb_recovery_objective_measurements
                WHERE objective_type=?
                ORDER BY measured_at DESC,id DESC LIMIT 1
                """, (rs, row) -> rs.getBigDecimal(1), type);
        return values.isEmpty() ? null : values.get(0);
    }

    private static long number(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }
}

@Service
class RecoveryComplianceAuditService {
    private final RecoveryComplianceAuditRepository snapshots;
    private final RecoveryComplianceSnapshotMetricsRepository metrics;
    private final ObjectMapper objectMapper;

    RecoveryComplianceAuditService(RecoveryComplianceAuditRepository snapshots,
            RecoveryComplianceSnapshotMetricsRepository metrics, ObjectMapper objectMapper) {
        this.snapshots = snapshots;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
    }

    ComplianceSnapshot create(CreateComplianceSnapshotRequest request, String actor) {
        Instant from = request.from();
        Instant to = request.to();
        BigDecimal rpoTarget = request.rpoTargetMinutes() == null
                ? new BigDecimal("60") : request.rpoTargetMinutes();
        BigDecimal rtoTarget = request.rtoTargetMinutes() == null
                ? new BigDecimal("120") : request.rtoTargetMinutes();

        if (from == null || to == null || !to.isAfter(from)
                || to.isAfter(Instant.now().plusSeconds(86400))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Provide a valid report window ending no later than tomorrow.");
        }
        validateTarget(rpoTarget, "RPO");
        validateTarget(rtoTarget, "RTO");

        ComplianceSnapshotSummary summary =
                metrics.calculate(from, to, rpoTarget, rtoTarget);
        String findingsJson;
        try {
            findingsJson = objectMapper.writeValueAsString(summary.findings());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize report findings.", e);
        }
        return snapshots.saveSnapshot(summary, from, to, rpoTarget, rtoTarget,
                findingsJson, actor);
    }

    List<ComplianceSnapshot> list(int limit) {
        return snapshots.list(Math.max(1, Math.min(limit, 200)));
    }

    ComplianceSnapshot get(long id, String actor) {
        ComplianceSnapshot snapshot = snapshots.find(id);
        if (snapshot == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Compliance snapshot not found.");
        snapshots.audit(id, "SNAPSHOT_VIEWED", actor, "Snapshot details viewed.");
        return snapshot;
    }

    List<ComplianceAuditEvent> audit(long id, String actor) {
        if (snapshots.find(id) == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Compliance snapshot not found.");
        snapshots.audit(id, "AUDIT_VIEWED", actor, "Snapshot audit history viewed.");
        return snapshots.auditForSnapshot(id);
    }

    ComplianceSnapshotComparison compare(long firstId, long secondId) {
        ComplianceSnapshot first = require(firstId);
        ComplianceSnapshot second = require(secondId);
        List<String> changes = new ArrayList<>();
        if (first.score() != second.score()) {
            changes.add("Score changed from " + first.score() + " to " + second.score() + ".");
        }
        if (!first.label().equals(second.label())) {
            changes.add("Label changed from " + first.label() + " to " + second.label() + ".");
        }
        if (!first.findingsJson().equals(second.findingsJson())) {
            changes.add("Finding set changed between snapshots.");
        }
        if (changes.isEmpty()) changes.add("No score, label, or finding changes detected.");
        return new ComplianceSnapshotComparison(firstId, secondId,
                second.score() - first.score(), first.label(), second.label(), changes);
    }

    private ComplianceSnapshot require(long id) {
        ComplianceSnapshot snapshot = snapshots.find(id);
        if (snapshot == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Compliance snapshot not found: " + id);
        return snapshot;
    }

    private static void validateTarget(BigDecimal target, String name) {
        if (target.signum() <= 0 || target.compareTo(new BigDecimal("1000000")) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    name + " target must be greater than zero and at most 1,000,000.");
        }
    }
}

@RestController
@RequestMapping("/api/recovery-compliance-audit")
class RecoveryComplianceAuditController {
    private final RecoveryComplianceAuditService service;

    RecoveryComplianceAuditController(RecoveryComplianceAuditService service) {
        this.service = service;
    }

    @PostMapping("/snapshots")
    @ResponseStatus(HttpStatus.CREATED)
    ComplianceSnapshot create(@RequestBody CreateComplianceSnapshotRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.create(request, auth.getName());
    }

    @GetMapping("/snapshots")
    List<ComplianceSnapshot> list(@RequestParam(defaultValue = "50") int limit) {
        return service.list(limit);
    }

    @GetMapping("/snapshots/{id}")
    ComplianceSnapshot get(@PathVariable long id,
            org.springframework.security.core.Authentication auth) {
        return service.get(id, auth.getName());
    }

    @GetMapping("/snapshots/{id}/audit")
    List<ComplianceAuditEvent> audit(@PathVariable long id,
            org.springframework.security.core.Authentication auth) {
        return service.audit(id, auth.getName());
    }

    @GetMapping("/compare")
    ComplianceSnapshotComparison compare(@RequestParam long firstId,
            @RequestParam long secondId) {
        return service.compare(firstId, secondId);
    }
}

/*
 * PostgreSQL schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_compliance_snapshots (
 *   id BIGSERIAL PRIMARY KEY,
 *   generated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   report_from TIMESTAMPTZ NOT NULL,
 *   report_to TIMESTAMPTZ NOT NULL,
 *   rpo_target_minutes NUMERIC(14,2) NOT NULL,
 *   rto_target_minutes NUMERIC(14,2) NOT NULL,
 *   total_drills BIGINT NOT NULL,
 *   completed_drills BIGINT NOT NULL,
 *   failed_drills BIGINT NOT NULL,
 *   overdue_drills BIGINT NOT NULL,
 *   verification_failures BIGINT NOT NULL,
 *   missing_evidence_drills BIGINT NOT NULL,
 *   checklist_failures BIGINT NOT NULL,
 *   checklist_pending BIGINT NOT NULL,
 *   measured_rpo_minutes NUMERIC(14,2),
 *   measured_rto_minutes NUMERIC(14,2),
 *   score INTEGER NOT NULL CHECK (score BETWEEN 0 AND 100),
 *   label VARCHAR(40) NOT NULL,
 *   findings_json JSONB NOT NULL,
 *   created_by VARCHAR(80) NOT NULL,
 *   CHECK (report_to > report_from)
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_compliance_audit (
 *   id BIGSERIAL PRIMARY KEY,
 *   snapshot_id BIGINT NOT NULL
 *     REFERENCES sb_recovery_compliance_snapshots(id),
 *   event_type VARCHAR(40) NOT NULL,
 *   actor VARCHAR(80) NOT NULL,
 *   details VARCHAR(1000) NOT NULL,
 *   occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_compliance_snapshots_generated
 *   ON sb_recovery_compliance_snapshots(generated_at DESC,id DESC);
 * CREATE INDEX IF NOT EXISTS idx_compliance_audit_snapshot
 *   ON sb_recovery_compliance_audit(snapshot_id,occurred_at,id);
 *
 * Example create request:
 * {
 *   "from": "2026-01-01T00:00:00Z",
 *   "to": "2027-01-01T00:00:00Z",
 *   "rpoTargetMinutes": 60,
 *   "rtoTargetMinutes": 120
 * }
 *
 * Production hardening:
 * - Add role-based access, tenant scoping, and separate report creators/reviewers.
 * - Restrict UPDATE and DELETE on snapshot/audit tables for the app role.
 * - Export signed snapshots to an independently controlled immutable store.
 * - Add pagination for audit events and snapshots.
 * - Capture the exact objective measurement IDs and source row identifiers.
 * - Add integration tests and reconcile metric definitions with Program 229.
 */
