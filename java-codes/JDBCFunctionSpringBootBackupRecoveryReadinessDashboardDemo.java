/*
 * Program 226: Spring Boot PostgreSQL Backup Recovery Readiness Dashboard
 *
 * Java 17+, Spring Boot 3.x:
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
 * Dashboard aggregates:
 *   - latest backup completion and freshness;
 *   - backup success/failure counts in a configurable lookback window;
 *   - recovery objective measurements, when available;
 *   - unresolved corrective actions and overdue work;
 *   - recovery-readiness findings and a transparent readiness score.
 *
 * IMPORTANT:
 * This is an operational readiness indicator, not proof that a restore will
 * succeed. It does not execute restores, validate WAL continuity, or infer
 * exact RPO from backup age. Objective measurements must be recorded by a
 * trusted measurement process. Retention actions and remediation are not
 * executed by this dashboard.
 *
 * Existing tables expected:
 *   sb_users(username,password_hash)
 *   sb_pitr_base_backups(id,backup_name,status,created_at,completed_at,error_message)
 *   sb_backup_corrective_actions(id,status,due_at)
 *
 * Optional table created below:
 *   sb_recovery_objective_measurements
 *
 * APIs (HTTP Basic authentication):
 *   GET /api/recovery-readiness/dashboard?lookbackHours=168&freshnessHours=24
 *   GET /api/recovery-readiness/findings
 *   POST /api/recovery-readiness/objective-measurements
 *
 * Apply the SQL schema in the comments before starting the application.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryReadinessDashboardDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryReadinessDashboardDemo.class, args);
    }
}

@Configuration
class RecoveryReadinessSecurityConfiguration {
    @Bean
    UserDetailsService recoveryReadinessUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_READINESS_VIEWER").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryReadinessSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-readiness/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record BackupReadinessStats(long total, long successful, long failed,
                            Instant latestCompletion, String latestBackupName) {}

record ObjectiveMeasurement(long id, String objectiveType, BigDecimal targetMinutes,
                            BigDecimal measuredMinutes, boolean compliant,
                            String sourceReference, Instant measuredAt,
                            String recordedBy) {}

record CorrectiveActionStats(long open, long inProgress, long overdue,
                             long completed) {}

record ReadinessFinding(String severity, String code, String description) {}

record RecoveryReadinessDashboard(
        Instant generatedAt,
        int lookbackHours,
        int freshnessThresholdHours,
        BackupReadinessStats backupStats,
        long latestBackupAgeMinutes,
        boolean backupFresh,
        ObjectiveMeasurement latestRpoMeasurement,
        ObjectiveMeasurement latestRtoMeasurement,
        CorrectiveActionStats correctiveActions,
        int readinessScore,
        String readinessLabel,
        List<ReadinessFinding> findings) {}

record CreateObjectiveMeasurementRequest(
        @NotBlank @Size(max = 10) String objectiveType,
        @NotNull @DecimalMin("0.01") BigDecimal targetMinutes,
        @NotNull @DecimalMin("0.00") BigDecimal measuredMinutes,
        @NotBlank @Size(max = 200) String sourceReference) {}

@Repository
class RecoveryReadinessRepository {
    private final JdbcTemplate jdbc;

    RecoveryReadinessRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    BackupReadinessStats backupStats(int lookbackHours) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS total,
                       COUNT(*) FILTER (WHERE status='COMPLETED') AS successful,
                       COUNT(*) FILTER (WHERE status='FAILED') AS failed
                FROM sb_pitr_base_backups
                WHERE created_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 hour')
                """, (rs, row) -> new BackupReadinessStats(
                rs.getLong("total"), rs.getLong("successful"), rs.getLong("failed"),
                null, null), lookbackHours);
    }

    BackupReadinessStats latestBackup() {
        List<BackupReadinessStats> rows = jdbc.query("""
                SELECT completed_at,backup_name
                FROM sb_pitr_base_backups
                WHERE status='COMPLETED' AND completed_at IS NOT NULL
                ORDER BY completed_at DESC,id DESC LIMIT 1
                """, (rs, row) -> new BackupReadinessStats(
                0, 0, 0, instant(rs.getTimestamp("completed_at")),
                rs.getString("backup_name")));
        return rows.isEmpty()
                ? new BackupReadinessStats(0, 0, 0, null, null) : rows.get(0);
    }

    ObjectiveMeasurement latestMeasurement(String type) {
        List<ObjectiveMeasurement> rows = jdbc.query("""
                SELECT id,objective_type,target_minutes,measured_minutes,
                       compliant,source_reference,measured_at,recorded_by
                FROM sb_recovery_objective_measurements
                WHERE objective_type=?
                ORDER BY measured_at DESC,id DESC LIMIT 1
                """, (rs, row) -> new ObjectiveMeasurement(
                rs.getLong("id"), rs.getString("objective_type"),
                rs.getBigDecimal("target_minutes"), rs.getBigDecimal("measured_minutes"),
                rs.getBoolean("compliant"), rs.getString("source_reference"),
                instant(rs.getTimestamp("measured_at")), rs.getString("recorded_by")),
                type);
        return rows.isEmpty() ? null : rows.get(0);
    }

    CorrectiveActionStats correctiveActionStats() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FILTER (WHERE status='OPEN') AS open_count,
                       COUNT(*) FILTER (WHERE status='IN_PROGRESS') AS progress_count,
                       COUNT(*) FILTER (WHERE status IN ('OPEN','IN_PROGRESS')
                         AND due_at < CURRENT_TIMESTAMP) AS overdue_count,
                       COUNT(*) FILTER (WHERE status='COMPLETED') AS completed_count
                FROM sb_backup_corrective_actions
                """, (rs, row) -> new CorrectiveActionStats(
                rs.getLong("open_count"), rs.getLong("progress_count"),
                rs.getLong("overdue_count"), rs.getLong("completed_count")));
    }

    @Transactional
    ObjectiveMeasurement saveMeasurement(CreateObjectiveMeasurementRequest request,
                                         String actor) {
        String type = request.objectiveType().trim().toUpperCase();
        if (!List.of("RPO", "RTO").contains(type)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "objectiveType must be RPO or RTO.");
        }
        boolean compliant = request.measuredMinutes()
                .compareTo(request.targetMinutes()) <= 0;
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_objective_measurements
                  (objective_type,target_minutes,measured_minutes,compliant,
                   source_reference,recorded_by)
                VALUES (?,?,?,?,?,?) RETURNING id
                """, Long.class, type, request.targetMinutes(),
                request.measuredMinutes(), compliant,
                request.sourceReference().trim(), actor);
        if (id == null) throw new IllegalStateException("Measurement insert failed.");
        return latestMeasurementById(id);
    }

    private ObjectiveMeasurement latestMeasurementById(long id) {
        return jdbc.queryForObject("""
                SELECT id,objective_type,target_minutes,measured_minutes,
                       compliant,source_reference,measured_at,recorded_by
                FROM sb_recovery_objective_measurements WHERE id=?
                """, (rs, row) -> new ObjectiveMeasurement(
                rs.getLong("id"), rs.getString("objective_type"),
                rs.getBigDecimal("target_minutes"), rs.getBigDecimal("measured_minutes"),
                rs.getBoolean("compliant"), rs.getString("source_reference"),
                instant(rs.getTimestamp("measured_at")), rs.getString("recorded_by")), id);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}

@Service
class RecoveryReadinessService {
    private final RecoveryReadinessRepository repository;

    RecoveryReadinessService(RecoveryReadinessRepository repository) {
        this.repository = repository;
    }

    RecoveryReadinessDashboard dashboard(int requestedLookback, int requestedFreshness) {
        int lookback = Math.max(1, Math.min(requestedLookback, 2160));
        int freshness = Math.max(1, Math.min(requestedFreshness, 720));
        Instant now = Instant.now();

        BackupReadinessStats window = repository.backupStats(lookback);
        BackupReadinessStats latest = repository.latestBackup();
        ObjectiveMeasurement rpo = repository.latestMeasurement("RPO");
        ObjectiveMeasurement rto = repository.latestMeasurement("RTO");
        CorrectiveActionStats actions = repository.correctiveActionStats();

        long ageMinutes = latest.latestCompletion() == null
                ? -1 : Math.max(0, Duration.between(latest.latestCompletion(), now).toMinutes());
        boolean fresh = ageMinutes >= 0 && ageMinutes <= freshness * 60L;

        List<ReadinessFinding> findings = new ArrayList<>();
        int score = 100;

        if (latest.latestCompletion() == null) {
            findings.add(new ReadinessFinding("CRITICAL", "NO_COMPLETED_BACKUP",
                    "No completed backup with a completion timestamp was found."));
            score -= 35;
        } else if (!fresh) {
            findings.add(new ReadinessFinding("HIGH", "BACKUP_STALE",
                    "The latest completed backup exceeds the configured freshness threshold."));
            score -= 25;
        }

        if (window.total() == 0) {
            findings.add(new ReadinessFinding("MEDIUM", "NO_RECENT_BACKUP_ACTIVITY",
                    "No backup records were created during the selected lookback window."));
            score -= 10;
        } else if (window.failed() > 0) {
            findings.add(new ReadinessFinding("HIGH", "RECENT_BACKUP_FAILURES",
                    window.failed() + " failed backup record(s) were found in the lookback window."));
            score -= (int) Math.min(25, window.failed() * 5);
        }

        if (rpo == null) {
            findings.add(new ReadinessFinding("MEDIUM", "RPO_MEASUREMENT_MISSING",
                    "No recorded RPO measurement is available."));
            score -= 10;
        } else if (!rpo.compliant()) {
            findings.add(new ReadinessFinding("HIGH", "RPO_NON_COMPLIANT",
                    "The latest recorded RPO measurement exceeds its target."));
            score -= 15;
        }

        if (rto == null) {
            findings.add(new ReadinessFinding("MEDIUM", "RTO_MEASUREMENT_MISSING",
                    "No recorded RTO measurement is available."));
            score -= 10;
        } else if (!rto.compliant()) {
            findings.add(new ReadinessFinding("HIGH", "RTO_NON_COMPLIANT",
                    "The latest recorded RTO measurement exceeds its target."));
            score -= 15;
        }

        if (actions.overdue() > 0) {
            findings.add(new ReadinessFinding("HIGH", "OVERDUE_CORRECTIVE_ACTIONS",
                    actions.overdue() + " corrective action(s) are overdue."));
            score -= (int) Math.min(20, actions.overdue() * 5);
        }

        score = Math.max(0, Math.min(100, score));
        String label = score >= 85 ? "READY_WITH_MONITORING"
                : score >= 65 ? "PARTIALLY_READY" : "READINESS_GAPS";
        return new RecoveryReadinessDashboard(now, lookback, freshness, window,
                ageMinutes, fresh, rpo, rto, actions, score, label, findings);
    }

    List<ReadinessFinding> findings(int lookback, int freshness) {
        return dashboard(lookback, freshness).findings();
    }

    ObjectiveMeasurement recordMeasurement(CreateObjectiveMeasurementRequest request,
                                             String actor) {
        return repository.saveMeasurement(request, actor);
    }
}

@RestController
@RequestMapping("/api/recovery-readiness")
class RecoveryReadinessController {
    private final RecoveryReadinessService service;

    RecoveryReadinessController(RecoveryReadinessService service) {
        this.service = service;
    }

    @GetMapping("/dashboard")
    RecoveryReadinessDashboard dashboard(
            @RequestParam(defaultValue = "168") int lookbackHours,
            @RequestParam(defaultValue = "24") int freshnessHours) {
        return service.dashboard(lookbackHours, freshnessHours);
    }

    @GetMapping("/findings")
    List<ReadinessFinding> findings(
            @RequestParam(defaultValue = "168") int lookbackHours,
            @RequestParam(defaultValue = "24") int freshnessHours) {
        return service.findings(lookbackHours, freshnessHours);
    }

    @PostMapping("/objective-measurements")
    @ResponseStatus(HttpStatus.CREATED)
    ObjectiveMeasurement recordMeasurement(
            @Valid @RequestBody CreateObjectiveMeasurementRequest request,
            org.springframework.security.core.Authentication authentication) {
        return service.recordMeasurement(request, authentication.getName());
    }
}

/*
 * Optional schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_objective_measurements (
 *   id BIGSERIAL PRIMARY KEY,
 *   objective_type VARCHAR(10) NOT NULL CHECK (objective_type IN ('RPO','RTO')),
 *   target_minutes NUMERIC(12,2) NOT NULL CHECK (target_minutes > 0),
 *   measured_minutes NUMERIC(12,2) NOT NULL CHECK (measured_minutes >= 0),
 *   compliant BOOLEAN NOT NULL,
 *   source_reference VARCHAR(200) NOT NULL,
 *   measured_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   recorded_by VARCHAR(80) NOT NULL
 * );
 *
 * Helpful indexes:
 * CREATE INDEX IF NOT EXISTS idx_pitr_backup_status_created
 *   ON sb_pitr_base_backups(status,created_at DESC);
 * CREATE INDEX IF NOT EXISTS idx_recovery_objective_latest
 *   ON sb_recovery_objective_measurements(objective_type,measured_at DESC);
 * CREATE INDEX IF NOT EXISTS idx_backup_actions_status_due
 *   ON sb_backup_corrective_actions(status,due_at);
 *
 * Example measurement payload:
 * {
 *   "objectiveType": "RTO",
 *   "targetMinutes": 60,
 *   "measuredMinutes": 42.5,
 *   "sourceReference": "recovery-drill-2026-12-20"
 * }
 *
 * Setup and operational notes:
 * 1. Confirm the existing backup table column names and status values. Adapt
 *    the repository queries if your schema differs.
 * 2. Apply the optional measurement schema and indexes.
 * 3. Record RPO/RTO only from measured recovery exercises or an approved
 *    measurement pipeline. Do not enter estimates as verified measurements.
 * 4. Tune lookback and freshness thresholds to your backup policy.
 * 5. Treat the score as a transparent heuristic, not a certification.
 * 6. Add pagination, audit logging, role-based read/write permissions, and
 *    automated integration tests before production deployment.
 */
