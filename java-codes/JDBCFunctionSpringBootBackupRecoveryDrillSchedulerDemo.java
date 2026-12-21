/*
 * Program 227: Spring Boot PostgreSQL Backup Recovery Drill Scheduler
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
 * Capabilities:
 *   - create, list and inspect scheduled recovery drills;
 *   - prevent scheduling a drill in the past;
 *   - assign an owner and planned start/end window;
 *   - transition drills through PLANNED, IN_PROGRESS, COMPLETED,
 *     FAILED and CANCELLED;
 *   - record measured recovery duration, verification result and notes;
 *   - identify upcoming and overdue drills;
 *   - summarize completion, failure and overdue rates.
 *
 * SAFETY:
 * This is a planning and evidence-tracking service. It does NOT execute a
 * database restore, modify backups, replay WAL, or certify recoverability.
 * Operators must perform drills through an approved isolated environment.
 * Do not include credentials, secrets, or sensitive customer data in notes.
 *
 * APIs (HTTP Basic authentication):
 *   POST /api/recovery-drills
 *   GET  /api/recovery-drills?limit=50
 *   GET  /api/recovery-drills/{id}
 *   GET  /api/recovery-drills/upcoming?withinDays=30
 *   GET  /api/recovery-drills/overdue
 *   GET  /api/recovery-drills/summary
 *   PUT  /api/recovery-drills/{id}/start
 *   PUT  /api/recovery-drills/{id}/complete
 *   PUT  /api/recovery-drills/{id}/fail
 *   PUT  /api/recovery-drills/{id}/cancel
 *
 * Existing table expected:
 *   sb_users(username,password_hash)
 *
 * Apply the schema at the bottom before starting the application.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryDrillSchedulerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryDrillSchedulerDemo.class, args);
    }
}

@Configuration
class RecoveryDrillSecurityConfiguration {
    @Bean
    UserDetailsService recoveryDrillUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_DRILL_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryDrillSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-drills/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record CreateRecoveryDrillRequest(
        @NotBlank @Size(max = 120) String drillName,
        @NotBlank @Size(max = 80) String owner,
        @NotNull @Future Instant plannedStart,
        @NotNull @Future Instant plannedEnd,
        @NotBlank @Size(max = 500) String objective,
        @Size(max = 500) String environmentReference) {}

record RecoveryDrill(long id, String drillName, String owner,
                     Instant plannedStart, Instant plannedEnd,
                     String objective, String environmentReference,
                     String status, Instant actualStart, Instant actualEnd,
                     BigDecimal measuredRecoveryMinutes,
                     Boolean verificationPassed, String resultNotes,
                     String createdBy, Instant createdAt, Instant updatedAt) {}

record CompleteRecoveryDrillRequest(
        @NotNull @DecimalMin("0.00") BigDecimal measuredRecoveryMinutes,
        @NotNull Boolean verificationPassed,
        @NotBlank @Size(max = 2000) String resultNotes) {}

record FailRecoveryDrillRequest(
        @NotBlank @Size(max = 2000) String failureSummary) {}

record CancelRecoveryDrillRequest(
        @NotBlank @Size(max = 500) String cancellationReason) {}

record RecoveryDrillSummary(long total, long planned, long inProgress,
                            long completed, long failed, long cancelled,
                            long overdue, long verificationPassed,
                            long verificationFailed) {}

@Repository
class RecoveryDrillRepository {
    private final JdbcTemplate jdbc;

    RecoveryDrillRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    RecoveryDrill create(CreateRecoveryDrillRequest request, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_backup_recovery_drills
                  (drill_name,owner,planned_start,planned_end,objective,
                   environment_reference,status,created_by)
                VALUES (?,?,?,?,?,?,'PLANNED',?) RETURNING id
                """, Long.class, request.drillName().trim(), request.owner().trim(),
                Timestamp.from(request.plannedStart()), Timestamp.from(request.plannedEnd()),
                request.objective().trim(), cleanOptional(request.environmentReference()),
                actor);
        if (id == null) throw new IllegalStateException("Could not create drill.");
        return find(id);
    }

    RecoveryDrill find(long id) {
        try {
            return jdbc.queryForObject("""
                    SELECT * FROM sb_backup_recovery_drills WHERE id=?
                    """, (rs, row) -> map(rs), id);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    List<RecoveryDrill> list(int limit) {
        return jdbc.query("""
                SELECT * FROM sb_backup_recovery_drills
                ORDER BY planned_start DESC,id DESC LIMIT ?
                """, (rs, row) -> map(rs), limit);
    }

    List<RecoveryDrill> upcoming(int withinDays) {
        return jdbc.query("""
                SELECT * FROM sb_backup_recovery_drills
                WHERE status='PLANNED'
                  AND planned_start >= CURRENT_TIMESTAMP
                  AND planned_start < CURRENT_TIMESTAMP + (? * INTERVAL '1 day')
                ORDER BY planned_start ASC LIMIT 200
                """, (rs, row) -> map(rs), withinDays);
    }

    List<RecoveryDrill> overdue() {
        return jdbc.query("""
                SELECT * FROM sb_backup_recovery_drills
                WHERE status='PLANNED' AND planned_end < CURRENT_TIMESTAMP
                ORDER BY planned_end ASC LIMIT 200
                """, (rs, row) -> map(rs));
    }

    @Transactional
    RecoveryDrill start(long id) {
        int changed = jdbc.update("""
                UPDATE sb_backup_recovery_drills
                SET status='IN_PROGRESS',actual_start=CURRENT_TIMESTAMP,
                    updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='PLANNED'
                """, id);
        return changed == 1 ? find(id) : null;
    }

    @Transactional
    RecoveryDrill complete(long id, CompleteRecoveryDrillRequest request) {
        int changed = jdbc.update("""
                UPDATE sb_backup_recovery_drills
                SET status='COMPLETED',actual_end=CURRENT_TIMESTAMP,
                    measured_recovery_minutes=?,verification_passed=?,
                    result_notes=?,updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='IN_PROGRESS'
                """, request.measuredRecoveryMinutes(), request.verificationPassed(),
                request.resultNotes().trim(), id);
        return changed == 1 ? find(id) : null;
    }

    @Transactional
    RecoveryDrill fail(long id, String failureSummary) {
        int changed = jdbc.update("""
                UPDATE sb_backup_recovery_drills
                SET status='FAILED',actual_end=CURRENT_TIMESTAMP,
                    verification_passed=FALSE,result_notes=?,
                    updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='IN_PROGRESS'
                """, failureSummary.trim(), id);
        return changed == 1 ? find(id) : null;
    }

    @Transactional
    RecoveryDrill cancel(long id, String reason) {
        int changed = jdbc.update("""
                UPDATE sb_backup_recovery_drills
                SET status='CANCELLED',result_notes=?,
                    updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='PLANNED'
                """, reason.trim(), id);
        return changed == 1 ? find(id) : null;
    }

    RecoveryDrillSummary summary() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS total,
                  COUNT(*) FILTER (WHERE status='PLANNED') AS planned,
                  COUNT(*) FILTER (WHERE status='IN_PROGRESS') AS in_progress,
                  COUNT(*) FILTER (WHERE status='COMPLETED') AS completed,
                  COUNT(*) FILTER (WHERE status='FAILED') AS failed,
                  COUNT(*) FILTER (WHERE status='CANCELLED') AS cancelled,
                  COUNT(*) FILTER (WHERE status='PLANNED'
                    AND planned_end < CURRENT_TIMESTAMP) AS overdue,
                  COUNT(*) FILTER (WHERE verification_passed=TRUE) AS verification_passed,
                  COUNT(*) FILTER (WHERE verification_passed=FALSE) AS verification_failed
                FROM sb_backup_recovery_drills
                """, (rs, row) -> new RecoveryDrillSummary(
                rs.getLong("total"), rs.getLong("planned"),
                rs.getLong("in_progress"), rs.getLong("completed"),
                rs.getLong("failed"), rs.getLong("cancelled"),
                rs.getLong("overdue"), rs.getLong("verification_passed"),
                rs.getLong("verification_failed")));
    }

    private RecoveryDrill map(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp measuredStart = rs.getTimestamp("actual_start");
        Timestamp measuredEnd = rs.getTimestamp("actual_end");
        return new RecoveryDrill(
                rs.getLong("id"), rs.getString("drill_name"), rs.getString("owner"),
                instant(rs.getTimestamp("planned_start")),
                instant(rs.getTimestamp("planned_end")), rs.getString("objective"),
                rs.getString("environment_reference"), rs.getString("status"),
                instant(measuredStart), instant(measuredEnd),
                rs.getBigDecimal("measured_recovery_minutes"),
                (Boolean) rs.getObject("verification_passed"),
                rs.getString("result_notes"), rs.getString("created_by"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static String cleanOptional(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}

@Service
class RecoveryDrillService {
    private final RecoveryDrillRepository repository;

    RecoveryDrillService(RecoveryDrillRepository repository) {
        this.repository = repository;
    }

    RecoveryDrill create(CreateRecoveryDrillRequest request, String actor) {
        if (!request.plannedEnd().isAfter(request.plannedStart())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "plannedEnd must be later than plannedStart.");
        }
        if (Duration.between(request.plannedStart(), request.plannedEnd()).toDays() > 7) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A drill planning window cannot exceed seven days.");
        }
        return repository.create(request, actor);
    }

    RecoveryDrill find(long id) {
        RecoveryDrill drill = repository.find(id);
        if (drill == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Recovery drill not found.");
        return drill;
    }

    List<RecoveryDrill> list(int limit) {
        return repository.list(Math.max(1, Math.min(limit, 200)));
    }

    List<RecoveryDrill> upcoming(int withinDays) {
        return repository.upcoming(Math.max(1, Math.min(withinDays, 365)));
    }

    List<RecoveryDrill> overdue() {
        return repository.overdue();
    }

    RecoveryDrill start(long id) {
        RecoveryDrill result = repository.start(id);
        if (result == null) throw invalidTransition(id, "start");
        return result;
    }

    RecoveryDrill complete(long id, CompleteRecoveryDrillRequest request) {
        RecoveryDrill result = repository.complete(id, request);
        if (result == null) throw invalidTransition(id, "complete");
        return result;
    }

    RecoveryDrill fail(long id, FailRecoveryDrillRequest request) {
        RecoveryDrill result = repository.fail(id, request.failureSummary());
        if (result == null) throw invalidTransition(id, "fail");
        return result;
    }

    RecoveryDrill cancel(long id, CancelRecoveryDrillRequest request) {
        RecoveryDrill result = repository.cancel(id, request.cancellationReason());
        if (result == null) throw invalidTransition(id, "cancel");
        return result;
    }

    RecoveryDrillSummary summary() {
        return repository.summary();
    }

    private ResponseStatusException invalidTransition(long id, String operation) {
        if (repository.find(id) == null) {
            return new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Recovery drill not found.");
        }
        return new ResponseStatusException(HttpStatus.CONFLICT,
                "Cannot " + operation + " a drill in its current status.");
    }
}

@RestController
@RequestMapping("/api/recovery-drills")
class RecoveryDrillController {
    private final RecoveryDrillService service;

    RecoveryDrillController(RecoveryDrillService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    RecoveryDrill create(@Valid @RequestBody CreateRecoveryDrillRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.create(request, auth.getName());
    }

    @GetMapping
    List<RecoveryDrill> list(@RequestParam(defaultValue = "50") int limit) {
        return service.list(limit);
    }

    @GetMapping("/{id}")
    RecoveryDrill find(@PathVariable long id) {
        return service.find(id);
    }

    @GetMapping("/upcoming")
    List<RecoveryDrill> upcoming(
            @RequestParam(defaultValue = "30") int withinDays) {
        return service.upcoming(withinDays);
    }

    @GetMapping("/overdue")
    List<RecoveryDrill> overdue() {
        return service.overdue();
    }

    @GetMapping("/summary")
    RecoveryDrillSummary summary() {
        return service.summary();
    }

    @PutMapping("/{id}/start")
    RecoveryDrill start(@PathVariable long id) {
        return service.start(id);
    }

    @PutMapping("/{id}/complete")
    RecoveryDrill complete(@PathVariable long id,
            @Valid @RequestBody CompleteRecoveryDrillRequest request) {
        return service.complete(id, request);
    }

    @PutMapping("/{id}/fail")
    RecoveryDrill fail(@PathVariable long id,
            @Valid @RequestBody FailRecoveryDrillRequest request) {
        return service.fail(id, request);
    }

    @PutMapping("/{id}/cancel")
    RecoveryDrill cancel(@PathVariable long id,
            @Valid @RequestBody CancelRecoveryDrillRequest request) {
        return service.cancel(id, request);
    }
}

/*
 * PostgreSQL schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_backup_recovery_drills (
 *   id BIGSERIAL PRIMARY KEY,
 *   drill_name VARCHAR(120) NOT NULL,
 *   owner VARCHAR(80) NOT NULL,
 *   planned_start TIMESTAMPTZ NOT NULL,
 *   planned_end TIMESTAMPTZ NOT NULL,
 *   objective VARCHAR(500) NOT NULL,
 *   environment_reference VARCHAR(500),
 *   status VARCHAR(20) NOT NULL DEFAULT 'PLANNED'
 *     CHECK (status IN ('PLANNED','IN_PROGRESS','COMPLETED','FAILED','CANCELLED')),
 *   actual_start TIMESTAMPTZ,
 *   actual_end TIMESTAMPTZ,
 *   measured_recovery_minutes NUMERIC(12,2)
 *     CHECK (measured_recovery_minutes IS NULL OR measured_recovery_minutes >= 0),
 *   verification_passed BOOLEAN,
 *   result_notes VARCHAR(2000),
 *   created_by VARCHAR(80) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   CHECK (planned_end > planned_start),
 *   CHECK (actual_end IS NULL OR actual_start IS NOT NULL)
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_drills_status_start
 *   ON sb_backup_recovery_drills(status,planned_start);
 * CREATE INDEX IF NOT EXISTS idx_recovery_drills_planned_end
 *   ON sb_backup_recovery_drills(status,planned_end);
 *
 * Example create payload:
 * {
 *   "drillName": "Quarterly isolated restore validation",
 *   "owner": "database-operations",
 *   "plannedStart": "2027-01-15T04:00:00Z",
 *   "plannedEnd": "2027-01-15T06:00:00Z",
 *   "objective": "Restore a test backup in an isolated environment and verify application checks.",
 *   "environmentReference": "isolated-recovery-lab-01"
 * }
 *
 * Example completion payload:
 * {
 *   "measuredRecoveryMinutes": 48.5,
 *   "verificationPassed": true,
 *   "resultNotes": "Restore completed in isolated test environment; validation checklist passed."
 * }
 *
 * Operational notes:
 * - Restrict drill creation and status transitions to authorized operators.
 * - Add an audit log and immutable evidence references before production use.
 * - Consider idempotency keys and optimistic locking for concurrent operators.
 * - Configure database backup and retention for the scheduler's own records.
 * - Validate that the drill actually ran before recording its result.
 * - A COMPLETED status records operator input; it does not independently verify
 *   restore success.
 */
