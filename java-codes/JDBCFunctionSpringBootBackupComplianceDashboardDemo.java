/*
 * Program 224: Spring Boot PostgreSQL Backup Compliance Dashboard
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
 *
 * Dashboard capabilities:
 *   - evaluates backup freshness against configurable policy;
 *   - checks completed backup inventory and failed backup records;
 *   - reports retention candidates without deleting anything;
 *   - summarizes RTO/RPO objective evaluation results;
 *   - persists point-in-time compliance snapshots for trend reporting.
 *
 * IMPORTANT:
 * This is an operational reporting example, not a backup deletion engine.
 * Retention candidates are informational. Validate legal holds, dependencies,
 * backup chains and restore requirements before any deletion. The RPO values
 * are the backup-age proxy from Program 223, not exact WAL/LSN-derived RPO.
 *
 * APIs (HTTP Basic authentication):
 *   GET  /api/backup-compliance/policy
 *   PUT  /api/backup-compliance/policy
 *   GET  /api/backup-compliance/dashboard
 *   GET  /api/backup-compliance/retention-candidates
 *   POST /api/backup-compliance/snapshots
 *   GET  /api/backup-compliance/snapshots
 *   GET  /api/backup-compliance/trends
 *
 * Existing tables used:
 *   sb_users, sb_pitr_base_backups, sb_recovery_objective_evaluations
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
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

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupComplianceDashboardDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootBackupComplianceDashboardDemo.class, args);
    }
}

@Configuration
class BackupComplianceSecurityConfiguration {
    @Bean
    UserDetailsService backupComplianceUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) {
                throw new UsernameNotFoundException("User not found.");
            }
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("BACKUP_COMPLIANCE_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain backupComplianceSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/backup-compliance/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record BackupCompliancePolicy(long id, int freshnessHours,
                              int retentionDays, int minimumCompletedBackups,
                              long rtoTargetSeconds, long rpoTargetSeconds,
                              Instant updatedAt, String updatedBy) {}

record UpdateBackupCompliancePolicyRequest(
        @NotNull @Min(1) Integer freshnessHours,
        @NotNull @Min(1) Integer retentionDays,
        @NotNull @Min(1) Integer minimumCompletedBackups,
        @NotNull @Min(1) Long rtoTargetSeconds,
        @NotNull @Min(1) Long rpoTargetSeconds) {}

record BackupComplianceDashboard(
        Instant generatedAt, BackupCompliancePolicy policy,
        long totalBackups, long completedBackups, long failedBackups,
        long staleCompletedBackups, long retentionCandidates,
        long completedBackupsWithinFreshnessWindow,
        long objectiveEvaluations, long rtoObjectivesMet,
        long rpoProxyObjectivesMet, long rtoTargetMisses,
        long rpoProxyTargetMisses, int complianceScore,
        String status, List<String> findings) {}

record RetentionCandidate(long backupId, String backupName,
                          Instant completedAt, long ageDays,
                          String note) {}

record ComplianceSnapshot(long id, Instant capturedAt,
                          long completedBackups, long failedBackups,
                          long staleBackups, long retentionCandidates,
                          long objectiveEvaluations, long rtoMisses,
                          long rpoProxyMisses, int complianceScore,
                          String status, String capturedBy) {}

record ComplianceTrendPoint(Instant capturedAt, int complianceScore,
                            long staleBackups, long retentionCandidates,
                            String status) {}

@Repository
class BackupComplianceRepository {
    private final JdbcTemplate jdbc;

    BackupComplianceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    BackupCompliancePolicy policy() {
        List<BackupCompliancePolicy> rows = jdbc.query("""
                SELECT id,freshness_hours,retention_days,minimum_completed_backups,
                       rto_target_seconds,rpo_target_seconds,updated_at,updated_by
                FROM sb_backup_compliance_policy
                WHERE id=1
                """, (rs, row) -> new BackupCompliancePolicy(
                rs.getLong("id"), rs.getInt("freshness_hours"),
                rs.getInt("retention_days"), rs.getInt("minimum_completed_backups"),
                rs.getLong("rto_target_seconds"), rs.getLong("rpo_target_seconds"),
                instant(rs.getTimestamp("updated_at")), rs.getString("updated_by")));
        if (rows.isEmpty()) {
            throw new IllegalStateException("Backup compliance policy is not configured.");
        }
        return rows.get(0);
    }

    @Transactional
    BackupCompliancePolicy updatePolicy(UpdateBackupCompliancePolicyRequest request,
                                        String actor) {
        jdbc.update("""
                INSERT INTO sb_backup_compliance_policy
                  (id,freshness_hours,retention_days,minimum_completed_backups,
                   rto_target_seconds,rpo_target_seconds,updated_at,updated_by)
                VALUES (1,?,?,?,?,?,CURRENT_TIMESTAMP,?)
                ON CONFLICT (id) DO UPDATE SET
                  freshness_hours=EXCLUDED.freshness_hours,
                  retention_days=EXCLUDED.retention_days,
                  minimum_completed_backups=EXCLUDED.minimum_completed_backups,
                  rto_target_seconds=EXCLUDED.rto_target_seconds,
                  rpo_target_seconds=EXCLUDED.rpo_target_seconds,
                  updated_at=CURRENT_TIMESTAMP,updated_by=EXCLUDED.updated_by
                """, request.freshnessHours(), request.retentionDays(),
                request.minimumCompletedBackups(), request.rtoTargetSeconds(),
                request.rpoTargetSeconds(), actor);
        return policy();
    }

    BackupCounts backupCounts(int freshnessHours) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS total_backups,
                       COUNT(*) FILTER (WHERE status='COMPLETED') AS completed_backups,
                       COUNT(*) FILTER (WHERE status='FAILED') AS failed_backups,
                       COUNT(*) FILTER (WHERE status='COMPLETED'
                         AND completed_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 hour'))
                         AS stale_backups,
                       COUNT(*) FILTER (WHERE status='COMPLETED'
                         AND completed_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 hour'))
                         AS fresh_backups
                FROM sb_pitr_base_backups
                """, (rs, row) -> new BackupCounts(
                rs.getLong("total_backups"), rs.getLong("completed_backups"),
                rs.getLong("failed_backups"), rs.getLong("stale_backups"),
                rs.getLong("fresh_backups")), freshnessHours, freshnessHours);
    }

    ObjectiveCounts objectiveCounts(long rtoTarget, long rpoTarget) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS total,
                       COUNT(*) FILTER (WHERE measured_rto_seconds <= ?) AS rto_met,
                       COUNT(*) FILTER (WHERE estimated_rpo_seconds <= ?) AS rpo_met,
                       COUNT(*) FILTER (WHERE measured_rto_seconds > ?) AS rto_misses,
                       COUNT(*) FILTER (WHERE estimated_rpo_seconds > ?) AS rpo_misses
                FROM sb_recovery_objective_evaluations
                """, (rs, row) -> new ObjectiveCounts(
                rs.getLong("total"), rs.getLong("rto_met"), rs.getLong("rpo_met"),
                rs.getLong("rto_misses"), rs.getLong("rpo_misses")),
                rtoTarget, rpoTarget, rtoTarget, rpoTarget);
    }

    List<RetentionCandidate> retentionCandidates(int retentionDays, int limit) {
        return jdbc.query("""
                SELECT id,backup_name,completed_at,
                       FLOOR(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP-completed_at))/86400)::BIGINT
                         AS age_days
                FROM sb_pitr_base_backups
                WHERE status='COMPLETED'
                  AND completed_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                ORDER BY completed_at ASC LIMIT ?
                """, (rs, row) -> new RetentionCandidate(
                rs.getLong("id"), rs.getString("backup_name"),
                instant(rs.getTimestamp("completed_at")), rs.getLong("age_days"),
                "Retention threshold exceeded; review dependencies and legal holds before action."),
                retentionDays, limit);
    }

    @Transactional
    ComplianceSnapshot saveSnapshot(BackupComplianceDashboard dashboard, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_backup_compliance_snapshots
                  (completed_backups,failed_backups,stale_backups,retention_candidates,
                   objective_evaluations,rto_misses,rpo_proxy_misses,
                   compliance_score,status,captured_by)
                VALUES (?,?,?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, dashboard.completedBackups(), dashboard.failedBackups(),
                dashboard.staleCompletedBackups(), dashboard.retentionCandidates(),
                dashboard.objectiveEvaluations(), dashboard.rtoTargetMisses(),
                dashboard.rpoProxyTargetMisses(), dashboard.complianceScore(),
                dashboard.status(), actor);
        if (id == null) throw new IllegalStateException("Could not save compliance snapshot.");
        return snapshot(id);
    }

    List<ComplianceSnapshot> snapshots(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_backup_compliance_snapshots
                ORDER BY captured_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapSnapshot(rs), limit);
    }

    List<ComplianceTrendPoint> trends(int limit) {
        return jdbc.query("""
                SELECT captured_at,compliance_score,stale_backups,
                       retention_candidates,status
                FROM sb_backup_compliance_snapshots
                ORDER BY captured_at ASC,id ASC LIMIT ?
                """, (rs, row) -> new ComplianceTrendPoint(
                instant(rs.getTimestamp("captured_at")), rs.getInt("compliance_score"),
                rs.getLong("stale_backups"), rs.getLong("retention_candidates"),
                rs.getString("status")), limit);
    }

    private ComplianceSnapshot snapshot(long id) {
        List<ComplianceSnapshot> rows = jdbc.query("""
                SELECT * FROM sb_backup_compliance_snapshots WHERE id=?
                """, (rs, row) -> mapSnapshot(rs), id);
        if (rows.isEmpty()) throw new IllegalStateException("Snapshot not found after insert.");
        return rows.get(0);
    }

    private ComplianceSnapshot mapSnapshot(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new ComplianceSnapshot(rs.getLong("id"),
                instant(rs.getTimestamp("captured_at")),
                rs.getLong("completed_backups"), rs.getLong("failed_backups"),
                rs.getLong("stale_backups"), rs.getLong("retention_candidates"),
                rs.getLong("objective_evaluations"), rs.getLong("rto_misses"),
                rs.getLong("rpo_proxy_misses"), rs.getInt("compliance_score"),
                rs.getString("status"), rs.getString("captured_by"));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    record BackupCounts(long total, long completed, long failed,
                        long stale, long fresh) {}
    record ObjectiveCounts(long total, long rtoMet, long rpoMet,
                           long rtoMisses, long rpoMisses) {}
}

@Service
class BackupComplianceService {
    private final BackupComplianceRepository repository;

    BackupComplianceService(BackupComplianceRepository repository) {
        this.repository = repository;
    }

    BackupCompliancePolicy policy() {
        return repository.policy();
    }

    BackupCompliancePolicy updatePolicy(UpdateBackupCompliancePolicyRequest request,
                                        String actor) {
        if (request.retentionDays() < request.freshnessHours() / 24) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Retention period must not be shorter than the freshness window.");
        }
        return repository.updatePolicy(request, actor);
    }

    BackupComplianceDashboard dashboard() {
        BackupCompliancePolicy policy = repository.policy();
        var backups = repository.backupCounts(policy.freshnessHours());
        var objectives = repository.objectiveCounts(
                policy.rtoTargetSeconds(), policy.rpoTargetSeconds());

        List<String> findings = new java.util.ArrayList<>();
        int checks = 0;
        int passed = 0;

        checks++;
        if (backups.completed() >= policy.minimumCompletedBackups()) passed++;
        else findings.add("Completed backup count is below the configured minimum.");

        checks++;
        if (backups.stale() == 0) passed++;
        else findings.add(backups.stale() + " completed backups exceed the freshness window.");

        checks++;
        if (backups.failed() == 0) passed++;
        else findings.add(backups.failed() + " backup records have FAILED status.");

        checks++;
        if (objectives.rtoMisses() == 0) passed++;
        else findings.add(objectives.rtoMisses() + " RTO evaluations exceed the current target.");

        checks++;
        if (objectives.rpoMisses() == 0) passed++;
        else findings.add(objectives.rpoMisses()
                + " backup-age RPO proxy evaluations exceed the current target.");

        int score = (int) Math.round(passed * 100.0 / checks);
        String status = passed == checks ? "COMPLIANT" : "ATTENTION_REQUIRED";
        if (objectives.total() == 0) {
            findings.add("No RTO/RPO evaluations exist yet; objective checks are provisionally counted as passing.");
        }
        return new BackupComplianceDashboard(Instant.now(), policy,
                backups.total(), backups.completed(), backups.failed(),
                backups.stale(), repository.retentionCandidates(
                        policy.retentionDays(), 100).size(),
                backups.fresh(), objectives.total(), objectives.rtoMet(),
                objectives.rpoMet(), objectives.rtoMisses(), objectives.rpoMisses(),
                score, status, List.copyOf(findings));
    }

    List<RetentionCandidate> retentionCandidates() {
        return repository.retentionCandidates(repository.policy().retentionDays(), 100);
    }

    ComplianceSnapshot capture(String actor) {
        return repository.saveSnapshot(dashboard(), actor);
    }

    List<ComplianceSnapshot> snapshots(int limit) {
        return repository.snapshots(Math.max(1, Math.min(limit, 200)));
    }

    List<ComplianceTrendPoint> trends(int limit) {
        return repository.trends(Math.max(1, Math.min(limit, 200)));
    }
}

@RestController
@RequestMapping("/api/backup-compliance")
class BackupComplianceController {
    private final BackupComplianceService service;

    BackupComplianceController(BackupComplianceService service) {
        this.service = service;
    }

    @GetMapping("/policy")
    BackupCompliancePolicy policy() {
        return service.policy();
    }

    @PutMapping("/policy")
    BackupCompliancePolicy updatePolicy(
            @Valid @RequestBody UpdateBackupCompliancePolicyRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.updatePolicy(request, auth.getName());
    }

    @GetMapping("/dashboard")
    BackupComplianceDashboard dashboard() {
        return service.dashboard();
    }

    @GetMapping("/retention-candidates")
    List<RetentionCandidate> retentionCandidates() {
        return service.retentionCandidates();
    }

    @PostMapping("/snapshots")
    @ResponseStatus(HttpStatus.CREATED)
    ComplianceSnapshot capture(org.springframework.security.core.Authentication auth) {
        return service.capture(auth.getName());
    }

    @GetMapping("/snapshots")
    List<ComplianceSnapshot> snapshots(@RequestParam(defaultValue = "50") int limit) {
        return service.snapshots(limit);
    }

    @GetMapping("/trends")
    List<ComplianceTrendPoint> trends(@RequestParam(defaultValue = "100") int limit) {
        return service.trends(limit);
    }
}

/*
 * Schema additions:
 *
 * CREATE TABLE IF NOT EXISTS sb_backup_compliance_policy (
 *   id BIGINT PRIMARY KEY CHECK (id=1),
 *   freshness_hours INTEGER NOT NULL CHECK (freshness_hours > 0),
 *   retention_days INTEGER NOT NULL CHECK (retention_days > 0),
 *   minimum_completed_backups INTEGER NOT NULL CHECK (minimum_completed_backups > 0),
 *   rto_target_seconds BIGINT NOT NULL CHECK (rto_target_seconds > 0),
 *   rpo_target_seconds BIGINT NOT NULL CHECK (rpo_target_seconds > 0),
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_by VARCHAR(80) NOT NULL
 * );
 *
 * INSERT INTO sb_backup_compliance_policy
 *   (id,freshness_hours,retention_days,minimum_completed_backups,
 *    rto_target_seconds,rpo_target_seconds,updated_by)
 * VALUES (1,24,30,1,3600,900,'system')
 * ON CONFLICT (id) DO NOTHING;
 *
 * CREATE TABLE IF NOT EXISTS sb_backup_compliance_snapshots (
 *   id BIGSERIAL PRIMARY KEY,
 *   captured_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   completed_backups BIGINT NOT NULL,
 *   failed_backups BIGINT NOT NULL,
 *   stale_backups BIGINT NOT NULL,
 *   retention_candidates BIGINT NOT NULL,
 *   objective_evaluations BIGINT NOT NULL,
 *   rto_misses BIGINT NOT NULL,
 *   rpo_proxy_misses BIGINT NOT NULL,
 *   compliance_score INTEGER NOT NULL CHECK (compliance_score BETWEEN 0 AND 100),
 *   status VARCHAR(30) NOT NULL,
 *   captured_by VARCHAR(80) NOT NULL
 * );
 *
 * Setup:
 * 1. Apply the schema and seed the singleton policy row.
 * 2. Ensure Programs 222 and 223 tables exist.
 * 3. Configure the database and authenticate using a user in sb_users.
 * 4. GET /api/backup-compliance/dashboard.
 * 5. Review /retention-candidates; this endpoint never deletes backups.
 * 6. POST /snapshots to store a point-in-time dashboard snapshot.
 * 7. GET /trends to compare saved snapshots.
 *
 * Production notes:
 * - Add role-based policy administration and approval for policy changes.
 * - Calculate compliance against defined backup chains and business services,
 *   not just a count of base-backup rows.
 * - Exclude backups under legal hold or required by dependent incrementals.
 * - Schedule snapshot capture and alert on compliance regressions.
 * - Distinguish missing objective measurements from successful measurements;
 *   this sample keeps the score simple and flags missing evaluations.
 * - RPO metrics remain backup-age proxies until WAL/LSN recovery evidence is used.
 */
