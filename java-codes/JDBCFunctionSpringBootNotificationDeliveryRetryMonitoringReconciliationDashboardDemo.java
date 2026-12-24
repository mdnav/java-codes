/*
 * Program 249: Notification Delivery Retry Monitoring & Reconciliation Dashboard API
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * Companion to Program 248's sb_notification_retry_jobs and
 * sb_notification_retry_attempts tables. This application creates those
 * tables if absent using the same column contract, then adds an audit table.
 *
 * Safety:
 * - UNKNOWN is never retried merely because an operator opened the dashboard.
 * - Reconciliation requires an explicit evidence-backed decision.
 * - NOT_DELIVERED_CONFIRMED can return a job to SCHEDULED only when retry
 *   budget remains; DELIVERY_CONFIRMED marks it SUCCEEDED.
 * - UNRESOLVED leaves it UNKNOWN.
 * - Every reconciliation decision is recorded with operator and evidence note.
 *
 * Configure APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD_BCRYPT before startup.
 * In production use Flyway/Liquibase, role-based authorization, CSRF protection
 * appropriate to the client, TLS, and an external identity provider.
 */
package demo.notifications.reconciliation;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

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
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
public class JDBCFunctionSpringBootNotificationDeliveryRetryMonitoringReconciliationDashboardDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationDeliveryRetryMonitoringReconciliationDashboardDemo.class, args);
    }
}

@Configuration
class ReconciliationSecurityConfiguration {
    @Bean
    PasswordEncoder reconciliationPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService reconciliationUsers(
            PasswordEncoder encoder,
            @Value("${APP_ADMIN_USERNAME:operator}") String username,
            @Value("${APP_ADMIN_PASSWORD_BCRYPT:}") String passwordHash) {
        if (passwordHash == null || !passwordHash.startsWith("$2")) {
            throw new IllegalStateException("Set APP_ADMIN_PASSWORD_BCRYPT to a BCrypt hash.");
        }
        return new InMemoryUserDetailsManager(
            User.withUsername(username).password(passwordHash).roles("OPERATOR", "RECONCILER").build());
    }

    @Bean
    SecurityFilterChain reconciliationSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
            .httpBasic(Customizer.withDefaults())
            .build();
    }
}

@Repository
class ReconciliationRepository {
    private final JdbcTemplate jdbc;

    ReconciliationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_retry_jobs (
              id BIGSERIAL PRIMARY KEY,
              source_dispatch_event_id VARCHAR(160) NOT NULL UNIQUE,
              idempotency_key_hash CHAR(64) NOT NULL,
              state VARCHAR(24) NOT NULL CHECK (state IN
                ('SCHEDULED','CLAIMED','SUCCEEDED','EXHAUSTED','UNKNOWN','CANCELLED')),
              failure_category VARCHAR(48) NOT NULL,
              attempt_count INTEGER NOT NULL DEFAULT 0,
              max_attempts INTEGER NOT NULL,
              next_attempt_at TIMESTAMPTZ NOT NULL,
              lease_token UUID,
              lease_owner VARCHAR(120),
              lease_until TIMESTAMPTZ,
              last_error VARCHAR(500),
              created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
              updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
            )
            """);
        jdbc.execute("""
            CREATE INDEX IF NOT EXISTS ix_sb_retry_dashboard_state_updated
            ON sb_notification_retry_jobs(state, updated_at DESC)
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_retry_attempts (
              id BIGSERIAL PRIMARY KEY,
              job_id BIGINT NOT NULL REFERENCES sb_notification_retry_jobs(id),
              attempt_no INTEGER NOT NULL,
              worker_id VARCHAR(120) NOT NULL,
              outcome VARCHAR(40) NOT NULL DEFAULT 'IN_PROGRESS',
              safe_error VARCHAR(500),
              started_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
              finished_at TIMESTAMPTZ,
              UNIQUE(job_id, attempt_no)
            )
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_retry_reconciliation_audit (
              id BIGSERIAL PRIMARY KEY,
              job_id BIGINT NOT NULL REFERENCES sb_notification_retry_jobs(id),
              previous_state VARCHAR(24) NOT NULL,
              decision VARCHAR(40) NOT NULL,
              resulting_state VARCHAR(24) NOT NULL,
              operator_id VARCHAR(120) NOT NULL,
              evidence_note VARCHAR(1000) NOT NULL,
              created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
            )
            """);
        jdbc.execute("""
            CREATE INDEX IF NOT EXISTS ix_sb_retry_reconcile_audit_job
            ON sb_notification_retry_reconciliation_audit(job_id, created_at DESC)
            """);
    }

    DashboardSummary summary() {
        Map<String, Object> counts = jdbc.queryForMap("""
            SELECT COUNT(*) AS total,
              COUNT(*) FILTER (WHERE state='SCHEDULED') AS scheduled,
              COUNT(*) FILTER (WHERE state='CLAIMED') AS claimed,
              COUNT(*) FILTER (WHERE state='SUCCEEDED') AS succeeded,
              COUNT(*) FILTER (WHERE state='EXHAUSTED') AS exhausted,
              COUNT(*) FILTER (WHERE state='UNKNOWN') AS unknown,
              COUNT(*) FILTER (WHERE state='CANCELLED') AS cancelled,
              COUNT(*) FILTER (WHERE state='SCHEDULED' AND next_attempt_at <= NOW()) AS due_now,
              COUNT(*) FILTER (WHERE state='CLAIMED' AND lease_until < NOW()) AS expired_claims
            FROM sb_notification_retry_jobs
            """);
        return new DashboardSummary(
            number(counts, "total"), number(counts, "scheduled"), number(counts, "claimed"),
            number(counts, "succeeded"), number(counts, "exhausted"), number(counts, "unknown"),
            number(counts, "cancelled"), number(counts, "due_now"), number(counts, "expired_claims"));
    }

    private long number(Map<String, Object> map, String key) {
        return ((Number) map.get(key)).longValue();
    }

    List<DashboardJob> findJobs(String state, String search, int limit, int offset) {
        String pattern = search == null || search.isBlank() ? null : "%" + escapeLike(search) + "%";
        return jdbc.query("""
            SELECT j.id, j.source_dispatch_event_id, j.idempotency_key_hash, j.state,
                   j.failure_category, j.attempt_count, j.max_attempts, j.next_attempt_at,
                   j.lease_owner, j.lease_until, j.last_error, j.created_at, j.updated_at,
                   (SELECT COUNT(*) FROM sb_notification_retry_attempts a WHERE a.job_id=j.id) AS attempts_recorded
            FROM sb_notification_retry_jobs j
            WHERE (? IS NULL OR j.state=?) AND
              (? IS NULL OR j.source_dispatch_event_id ILIKE ? ESCAPE '\\')
            ORDER BY CASE WHEN j.state='UNKNOWN' THEN 0 WHEN j.state='EXHAUSTED' THEN 1 ELSE 2 END,
                     j.updated_at DESC
            LIMIT ? OFFSET ?
            """, (rs, row) -> new DashboardJob(
                rs.getLong("id"), rs.getString("source_dispatch_event_id"),
                rs.getString("idempotency_key_hash"), rs.getString("state"),
                rs.getString("failure_category"), rs.getInt("attempt_count"),
                rs.getInt("max_attempts"), rs.getTimestamp("next_attempt_at").toInstant(),
                rs.getString("lease_owner"),
                rs.getTimestamp("lease_until") == null ? null : rs.getTimestamp("lease_until").toInstant(),
                rs.getString("last_error"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(), rs.getLong("attempts_recorded")),
            state, state, pattern, pattern, limit, offset);
    }

    private String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    List<AttemptDetail> attempts(long jobId) {
        return jdbc.query("""
            SELECT attempt_no, worker_id, outcome, safe_error, started_at, finished_at
            FROM sb_notification_retry_attempts WHERE job_id=? ORDER BY attempt_no
            """, (rs, row) -> new AttemptDetail(
                rs.getInt("attempt_no"), rs.getString("worker_id"), rs.getString("outcome"),
                rs.getString("safe_error"), rs.getTimestamp("started_at").toInstant(),
                rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant()),
            jobId);
    }

    List<ReconciliationAudit> audit(long jobId) {
        return jdbc.query("""
            SELECT previous_state, decision, resulting_state, operator_id, evidence_note, created_at
            FROM sb_notification_retry_reconciliation_audit
            WHERE job_id=? ORDER BY created_at DESC LIMIT 100
            """, (rs, row) -> new ReconciliationAudit(
                rs.getString("previous_state"), rs.getString("decision"),
                rs.getString("resulting_state"), rs.getString("operator_id"),
                rs.getString("evidence_note"), rs.getTimestamp("created_at").toInstant()), jobId);
    }

    @Transactional
    ReconciliationResult reconcile(long id, String decision, String operator, String evidence) {
        List<JobState> rows = jdbc.query("""
            SELECT state, attempt_count, max_attempts
            FROM sb_notification_retry_jobs WHERE id=? FOR UPDATE
            """, (rs, row) -> new JobState(
                rs.getString("state"), rs.getInt("attempt_count"), rs.getInt("max_attempts")), id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Retry job not found.");
        JobState job = rows.get(0);
        if (!"UNKNOWN".equals(job.state())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Only UNKNOWN jobs can be reconciled. Current state: " + job.state());
        }

        String nextState;
        switch (decision) {
            case "DELIVERY_CONFIRMED" -> nextState = "SUCCEEDED";
            case "NOT_DELIVERED_CONFIRMED" -> {
                if (job.attemptCount() >= job.maxAttempts()) nextState = "EXHAUSTED";
                else nextState = "SCHEDULED";
            }
            case "UNRESOLVED" -> nextState = "UNKNOWN";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported decision.");
        }

        jdbc.update("""
            INSERT INTO sb_notification_retry_reconciliation_audit
              (job_id, previous_state, decision, resulting_state, operator_id, evidence_note)
            VALUES (?, 'UNKNOWN', ?, ?, ?, ?)
            """, id, decision, nextState, operator, evidence);
        jdbc.update("""
            UPDATE sb_notification_retry_jobs
            SET state=?, failure_category=?, next_attempt_at=CASE WHEN ?='SCHEDULED'
                  THEN NOW() ELSE next_attempt_at END,
                last_error=CASE WHEN ?='UNKNOWN' THEN last_error ELSE NULL END,
                lease_token=NULL, lease_owner=NULL, lease_until=NULL, updated_at=NOW()
            WHERE id=? AND state='UNKNOWN'
            """, nextState, "RECONCILED_" + decision, nextState, nextState, id);
        return new ReconciliationResult(id, "UNKNOWN", decision, nextState,
            "Reconciliation decision recorded.");
    }

    private record JobState(String state, int attemptCount, int maxAttempts) {}
}

@Service
class ReconciliationDashboardService {
    private final ReconciliationRepository repository;

    ReconciliationDashboardService(ReconciliationRepository repository) {
        this.repository = repository;
    }

    @jakarta.annotation.PostConstruct
    void initialize() {
        repository.initialize();
    }

    DashboardSummary summary() {
        return repository.summary();
    }

    List<DashboardJob> jobs(String state, String search, int limit, int offset) {
        if (state != null && !List.of("SCHEDULED", "CLAIMED", "SUCCEEDED",
                "EXHAUSTED", "UNKNOWN", "CANCELLED").contains(state)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid state filter.");
        }
        return repository.findJobs(state, search, Math.min(limit, 100), Math.min(offset, 10000));
    }

    ReconciliationResult reconcile(long id, ReconcileRequest request, String operator) {
        return repository.reconcile(id, request.decision(), operator, request.evidenceNote());
    }

    List<AttemptDetail> attempts(long id) {
        return repository.attempts(id);
    }

    List<ReconciliationAudit> audit(long id) {
        return repository.audit(id);
    }
}

@RestController
@RequestMapping("/api/notification-retries/dashboard")
class ReconciliationDashboardController {
    private final ReconciliationDashboardService service;

    ReconciliationDashboardController(ReconciliationDashboardService service) {
        this.service = service;
    }

    @GetMapping("/summary")
    DashboardSummary summary() {
        return service.summary();
    }

    @GetMapping("/jobs")
    List<DashboardJob> jobs(
            @RequestParam(required = false) String state,
            @RequestParam(required = false) @Size(max = 100) String search,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset) {
        return service.jobs(state, search, limit, offset);
    }

    @GetMapping("/jobs/{id}/attempts")
    List<AttemptDetail> attempts(@PathVariable @Min(1) long id) {
        return service.attempts(id);
    }

    @GetMapping("/jobs/{id}/reconciliation-audit")
    List<ReconciliationAudit> audit(@PathVariable @Min(1) long id) {
        return service.audit(id);
    }

    @PostMapping("/jobs/{id}/reconcile")
    ReconciliationResult reconcile(
            @PathVariable @Min(1) long id,
            @RequestHeader("X-Operator-Id")
                @NotBlank @Pattern(regexp = "[A-Za-z0-9._@-]{1,120}") String operator,
            @Valid @RequestBody ReconcileRequest request) {
        return service.reconcile(id, request, operator);
    }
}

record DashboardSummary(long total, long scheduled, long claimed, long succeeded,
                        long exhausted, long unknown, long cancelled, long dueNow,
                        long expiredClaims) {}

record DashboardJob(long id, String sourceDispatchEventId, String idempotencyKeyHash,
                    String state, String failureCategory, int attemptCount, int maxAttempts,
                    Instant nextAttemptAt, String leaseOwner, Instant leaseUntil,
                    String lastError, Instant createdAt, Instant updatedAt, long attemptsRecorded) {}

record AttemptDetail(int attemptNumber, String workerId, String outcome, String safeError,
                     Instant startedAt, Instant finishedAt) {}

record ReconciliationAudit(String previousState, String decision, String resultingState,
                           String operatorId, String evidenceNote, Instant createdAt) {}

record ReconcileRequest(
    @NotBlank @Pattern(regexp = "DELIVERY_CONFIRMED|NOT_DELIVERED_CONFIRMED|UNRESOLVED")
    String decision,
    @NotBlank @Size(min = 10, max = 1000) String evidenceNote) {}

record ReconciliationResult(long jobId, String previousState, String decision,
                            String resultingState, String message) {}
