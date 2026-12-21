/*
 * Program 223: Spring Boot PostgreSQL RPO and RTO Measurement Demo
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
 * This service measures recovery objectives from the recovery-drill records
 * created by Program 222. It calculates:
 *   - observed recovery duration from started_at to completed_at (RTO measure);
 *   - estimated recovery point age from the selected backup's completion time
 *     to the drill's recovery reference time (a backup-age proxy for RPO);
 *   - whether observed values meet operator-configured RTO/RPO targets.
 *
 * IMPORTANT:
 * The RPO calculation here is a BACKUP-AGE PROXY, not an exact data-loss
 * measurement. Exact RPO requires identifying the latest committed transaction
 * or WAL/LSN recoverable at the restore point and comparing it with the failure
 * point. Likewise, restore duration is not full service recovery time unless
 * application validation and service availability timestamps are included.
 *
 * APIs (HTTP Basic authentication):
 *   POST /api/recovery-objectives/evaluate
 *   GET  /api/recovery-objectives
 *   GET  /api/recovery-objectives/{id}
 *   GET  /api/recovery-objectives/summary
 *
 * Uses existing sb_users, sb_pitr_base_backups and sb_recovery_drills tables.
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@SpringBootApplication
public class JDBCFunctionSpringBootRpoRtoMeasurementDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootRpoRtoMeasurementDemo.class, args);
    }
}

@Configuration
class RpoRtoSecurityConfiguration {
    @Bean
    UserDetailsService rpoRtoUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_OBJECTIVE_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain rpoRtoSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-objectives/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record EvaluateObjectiveRequest(
        @NotNull Long drillId,
        @NotNull @Min(1) Long rtoTargetSeconds,
        @NotNull @Min(1) Long rpoTargetSeconds) {}

record RecoveryObjectiveResult(
        long id, long drillId, String drillStatus,
        Instant backupCompletedAt, Instant restoreStartedAt,
        Instant restoreCompletedAt, long measuredRtoSeconds,
        long estimatedRpoSeconds, long rtoTargetSeconds,
        long rpoTargetSeconds, boolean rtoMet, boolean rpoProxyMet,
        String rpoMethod, String overallStatus, String notes,
        String evaluatedBy, Instant evaluatedAt) {}

record ObjectiveSummary(
        long evaluations, long rtoMetCount, long rtoMissCount,
        long rpoProxyMetCount, long rpoProxyMissCount,
        Double averageRtoSeconds, Double averageEstimatedRpoSeconds) {}

@Repository
class RecoveryObjectiveRepository {
    private final JdbcTemplate jdbc;

    RecoveryObjectiveRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    DrillMeasurement drill(long id) {
        List<DrillMeasurement> rows = jdbc.query("""
                SELECT d.id,d.status,d.started_at,d.completed_at,
                       b.completed_at AS backup_completed_at
                FROM sb_recovery_drills d
                JOIN sb_pitr_base_backups b ON b.id=d.backup_id
                WHERE d.id=?
                """, (rs, row) -> new DrillMeasurement(
                rs.getLong("id"), rs.getString("status"),
                instant(rs.getTimestamp("started_at")),
                instant(rs.getTimestamp("completed_at")),
                instant(rs.getTimestamp("backup_completed_at"))), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    RecoveryObjectiveResult save(DrillMeasurement drill,
            long rtoTarget, long rpoTarget, long rtoObserved,
            long rpoProxy, boolean rtoMet, boolean rpoMet,
            String status, String notes, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_objective_evaluations
                  (drill_id,drill_status,backup_completed_at,restore_started_at,
                   restore_completed_at,measured_rto_seconds,estimated_rpo_seconds,
                   rto_target_seconds,rpo_target_seconds,rto_met,rpo_proxy_met,
                   rpo_method,overall_status,notes,evaluated_by)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,
                   'BACKUP_AGE_PROXY',?,?,?) RETURNING id
                """, Long.class, drill.id(), drill.status(),
                Timestamp.from(drill.backupCompletedAt()),
                Timestamp.from(drill.startedAt()),
                Timestamp.from(drill.completedAt()), rtoObserved, rpoProxy,
                rtoTarget, rpoTarget, rtoMet, rpoMet, status, notes, actor);
        if (id == null) throw new IllegalStateException("Could not save evaluation.");
        return get(id);
    }

    RecoveryObjectiveResult get(long id) {
        List<RecoveryObjectiveResult> rows = jdbc.query("""
                SELECT * FROM sb_recovery_objective_evaluations WHERE id=?
                """, (rs, row) -> map(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<RecoveryObjectiveResult> all(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_objective_evaluations
                ORDER BY evaluated_at DESC,id DESC LIMIT ?
                """, (rs, row) -> map(rs), limit);
    }

    ObjectiveSummary summary() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS evaluations,
                       COUNT(*) FILTER (WHERE rto_met) AS rto_met_count,
                       COUNT(*) FILTER (WHERE NOT rto_met) AS rto_miss_count,
                       COUNT(*) FILTER (WHERE rpo_proxy_met) AS rpo_met_count,
                       COUNT(*) FILTER (WHERE NOT rpo_proxy_met) AS rpo_miss_count,
                       AVG(measured_rto_seconds) AS average_rto,
                       AVG(estimated_rpo_seconds) AS average_rpo
                FROM sb_recovery_objective_evaluations
                """, (rs, row) -> new ObjectiveSummary(
                rs.getLong("evaluations"), rs.getLong("rto_met_count"),
                rs.getLong("rto_miss_count"), rs.getLong("rpo_met_count"),
                rs.getLong("rpo_miss_count"),
                (Double) rs.getObject("average_rto"),
                (Double) rs.getObject("average_rpo")));
    }

    private RecoveryObjectiveResult map(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new RecoveryObjectiveResult(
                rs.getLong("id"), rs.getLong("drill_id"),
                rs.getString("drill_status"),
                instant(rs.getTimestamp("backup_completed_at")),
                instant(rs.getTimestamp("restore_started_at")),
                instant(rs.getTimestamp("restore_completed_at")),
                rs.getLong("measured_rto_seconds"),
                rs.getLong("estimated_rpo_seconds"),
                rs.getLong("rto_target_seconds"),
                rs.getLong("rpo_target_seconds"),
                rs.getBoolean("rto_met"), rs.getBoolean("rpo_proxy_met"),
                rs.getString("rpo_method"), rs.getString("overall_status"),
                rs.getString("notes"), rs.getString("evaluated_by"),
                instant(rs.getTimestamp("evaluated_at")));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    record DrillMeasurement(long id, String status, Instant startedAt,
                             Instant completedAt, Instant backupCompletedAt) {}
}

@Service
class RecoveryObjectiveService {
    private final RecoveryObjectiveRepository repository;

    RecoveryObjectiveService(RecoveryObjectiveRepository repository) {
        this.repository = repository;
    }

    RecoveryObjectiveResult evaluate(EvaluateObjectiveRequest request, String actor) {
        var drill = repository.drill(request.drillId());
        if (drill == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Recovery drill not found.");

        if (!"PASSED".equals(drill.status())
                && !"FAILED".equals(drill.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only a completed and verified recovery drill can be evaluated.");
        }
        if (drill.startedAt() == null || drill.completedAt() == null
                || drill.backupCompletedAt() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Required backup and restore timestamps are missing.");
        }

        long rto = Duration.between(drill.startedAt(), drill.completedAt()).getSeconds();
        long rpo = Duration.between(drill.backupCompletedAt(), drill.startedAt()).getSeconds();
        if (rto < 0 || rpo < 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Timestamps are inconsistent; check backup and drill records.");
        }

        boolean rtoMet = rto <= request.rtoTargetSeconds();
        boolean rpoMet = rpo <= request.rpoTargetSeconds();
        String overall = rtoMet && rpoMet ? "OBJECTIVES_MET" : "OBJECTIVES_MISSED";
        String notes = "RTO is measured restore interval. RPO is estimated using "
                + "backup completion-to-restore-start age and is only a proxy; "
                + "it does not inspect WAL/LSN or transaction commit positions. "
                + "Drill verification status: " + drill.status() + ".";
        return repository.save(drill, request.rtoTargetSeconds(),
                request.rpoTargetSeconds(), rto, rpo, rtoMet, rpoMet,
                overall, notes, actor);
    }

    RecoveryObjectiveResult get(long id) {
        RecoveryObjectiveResult result = repository.get(id);
        if (result == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Objective evaluation not found.");
        return result;
    }

    List<RecoveryObjectiveResult> all(int limit) {
        return repository.all(Math.max(1, Math.min(limit, 100)));
    }

    ObjectiveSummary summary() {
        return repository.summary();
    }
}

@RestController
@RequestMapping("/api/recovery-objectives")
class RecoveryObjectiveController {
    private final RecoveryObjectiveService service;

    RecoveryObjectiveController(RecoveryObjectiveService service) {
        this.service = service;
    }

    @PostMapping("/evaluate")
    @ResponseStatus(HttpStatus.CREATED)
    RecoveryObjectiveResult evaluate(
            @Valid @RequestBody EvaluateObjectiveRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.evaluate(request, auth.getName());
    }

    @GetMapping
    List<RecoveryObjectiveResult> all(
            @RequestParam(defaultValue = "25") int limit) {
        return service.all(limit);
    }

    @GetMapping("/{id}")
    RecoveryObjectiveResult get(@PathVariable long id) {
        return service.get(id);
    }

    @GetMapping("/summary")
    ObjectiveSummary summary() {
        return service.summary();
    }
}

/*
 * Schema addition:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_objective_evaluations (
 *   id BIGSERIAL PRIMARY KEY,
 *   drill_id BIGINT NOT NULL REFERENCES sb_recovery_drills(id),
 *   drill_status VARCHAR(24) NOT NULL,
 *   backup_completed_at TIMESTAMPTZ NOT NULL,
 *   restore_started_at TIMESTAMPTZ NOT NULL,
 *   restore_completed_at TIMESTAMPTZ NOT NULL,
 *   measured_rto_seconds BIGINT NOT NULL CHECK (measured_rto_seconds >= 0),
 *   estimated_rpo_seconds BIGINT NOT NULL CHECK (estimated_rpo_seconds >= 0),
 *   rto_target_seconds BIGINT NOT NULL CHECK (rto_target_seconds > 0),
 *   rpo_target_seconds BIGINT NOT NULL CHECK (rpo_target_seconds > 0),
 *   rto_met BOOLEAN NOT NULL,
 *   rpo_proxy_met BOOLEAN NOT NULL,
 *   rpo_method VARCHAR(40) NOT NULL,
 *   overall_status VARCHAR(24) NOT NULL CHECK
 *     (overall_status IN ('OBJECTIVES_MET','OBJECTIVES_MISSED')),
 *   notes VARCHAR(1500) NOT NULL,
 *   evaluated_by VARCHAR(80) NOT NULL,
 *   evaluated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * Example:
 * POST /api/recovery-objectives/evaluate
 * {
 *   "drillId": 12,
 *   "rtoTargetSeconds": 3600,
 *   "rpoTargetSeconds": 900
 * }
 *
 * Setup:
 * 1. Apply the schema after Programs 222 tables are installed.
 * 2. Complete and verify a recovery drill (status PASSED or FAILED).
 * 3. Submit the drill ID and RTO/RPO targets.
 * 4. Inspect the evaluation and summary endpoints.
 *
 * Production improvements:
 * - Record incident/failure timestamp and actual recovery service-ready time.
 * - Derive RPO from PostgreSQL recovery target, timeline and WAL/LSN evidence.
 * - Use UTC timestamps from trusted system clocks and monitor clock drift.
 * - Track target versions, workload, backup type and drill environment.
 * - Apply authorization roles and immutable audit retention.
 */
