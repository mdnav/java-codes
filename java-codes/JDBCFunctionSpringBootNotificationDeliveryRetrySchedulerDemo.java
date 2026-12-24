/*
 * Program 248: Notification Delivery Retry Scheduler
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * Reliability contract:
 * - Only TRANSIENT_DEFINITE_FAILURE may be scheduled for retry.
 * - PERMANENT_FAILURE is marked EXHAUSTED for handoff to Program 247's DLQ.
 * - AMBIGUOUS is marked UNKNOWN and is never automatically retried.
 * - An expired worker lease becomes UNKNOWN; lease expiry is not proof that
 *   an external provider did not accept the notification.
 * - A worker must use Program 246's idempotency manager before sending.
 *
 * Configure:
 *   APP_ADMIN_USERNAME=operator
 *   APP_ADMIN_PASSWORD_BCRYPT=<BCrypt encoded password>
 *   RETRY_SCHEDULER_ENABLED=false (default)
 *   RETRY_SCHEDULER_SWEEP_MS=30000
 *   RETRY_MAX_ATTEMPTS=5
 *   RETRY_BASE_DELAY_SECONDS=30
 *   RETRY_MAX_DELAY_SECONDS=3600
 *   RETRY_JITTER_PERCENT=20
 *
 * The application creates its demo tables on startup. In production, move
 * this DDL into Flyway/Liquibase migrations and use a dedicated DB role.
 */
package demo.notifications.retry;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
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
@EnableScheduling
public class JDBCFunctionSpringBootNotificationDeliveryRetrySchedulerDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootNotificationDeliveryRetrySchedulerDemo.class, args);
    }
}

@Configuration
class RetrySecurityConfiguration {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    // Demo operator identity is externalized; never commit credentials.
    @Bean
    UserDetailsService userDetailsService(
            PasswordEncoder encoder,
            @Value("${APP_ADMIN_USERNAME:operator}") String username,
            @Value("${APP_ADMIN_PASSWORD_BCRYPT:}") String passwordHash) {
        if (passwordHash == null || !passwordHash.startsWith("$2")) {
            throw new IllegalStateException(
                    "Set APP_ADMIN_PASSWORD_BCRYPT to a BCrypt password hash before starting the API.");
        }
        return new InMemoryUserDetailsManager(
                User.withUsername(username).password(passwordHash).roles("OPERATOR", "WORKER").build());
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health").permitAll()
                        .anyRequest().authenticated())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

@Repository
class RetryJobRepository {
    private final JdbcTemplate jdbc;

    RetryJobRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void initializeSchema() {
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
            CREATE INDEX IF NOT EXISTS ix_sb_retry_due
            ON sb_notification_retry_jobs(state, next_attempt_at)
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
    }

    int create(String eventId, String keyHash, int maxAttempts) {
        return jdbc.update("""
            INSERT INTO sb_notification_retry_jobs
              (source_dispatch_event_id, idempotency_key_hash, state,
               failure_category, max_attempts, next_attempt_at)
            VALUES (?, ?, 'SCHEDULED', 'TRANSIENT_DEFINITE_FAILURE', ?, NOW())
            ON CONFLICT (source_dispatch_event_id) DO NOTHING
            """, eventId, keyHash, maxAttempts);
    }

    @Transactional
    List<RetryClaim> claimDue(String worker, int limit, int leaseSeconds) {
        List<Long> ids = jdbc.query("""
            SELECT id FROM sb_notification_retry_jobs
            WHERE state='SCHEDULED' AND next_attempt_at <= NOW()
              AND attempt_count < max_attempts
            ORDER BY next_attempt_at, id
            FOR UPDATE SKIP LOCKED LIMIT ?
            """, (rs, n) -> rs.getLong(1), limit);

        return ids.stream().map(id -> {
            UUID token = UUID.randomUUID();
            int changed = jdbc.update("""
                UPDATE sb_notification_retry_jobs
                SET state='CLAIMED', attempt_count=attempt_count+1,
                    lease_token=?, lease_owner=?, lease_until=NOW() + (? * INTERVAL '1 second'),
                    updated_at=NOW()
                WHERE id=? AND state='SCHEDULED'
                """, token, worker, leaseSeconds, id);
            if (changed != 1) return null;
            Integer attemptNo = jdbc.queryForObject(
                    "SELECT attempt_count FROM sb_notification_retry_jobs WHERE id=?",
                    Integer.class, id);
            jdbc.update("""
                INSERT INTO sb_notification_retry_attempts(job_id, attempt_no, worker_id)
                VALUES (?, ?, ?)
                """, id, attemptNo, worker);
            return jdbc.queryForObject("""
                SELECT id, source_dispatch_event_id, idempotency_key_hash,
                       attempt_count, max_attempts, lease_token, lease_until
                FROM sb_notification_retry_jobs WHERE id=?
                """, (rs, n) -> new RetryClaim(
                        rs.getLong("id"), rs.getString("source_dispatch_event_id"),
                        rs.getString("idempotency_key_hash"), rs.getInt("attempt_count"),
                        rs.getInt("max_attempts"), rs.getObject("lease_token", UUID.class),
                        rs.getTimestamp("lease_until").toInstant()), id);
        }).filter(java.util.Objects::nonNull).toList();
    }

    @Transactional
    void complete(long id, UUID token, String worker, String outcome,
                  String safeError, Instant nextAttemptAt) {
        var rows = jdbc.query("""
            SELECT attempt_count, max_attempts FROM sb_notification_retry_jobs
            WHERE id=? AND state='CLAIMED' AND lease_token=? AND lease_owner=?
            FOR UPDATE
            """, (rs, n) -> new int[]{rs.getInt(1), rs.getInt(2)}, id, token, worker);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Claim is stale or does not belong to this worker.");
        int attemptNo = rows.get(0)[0];
        int maxAttempts = rows.get(0)[1];

        String nextState;
        switch (outcome) {
            case "SENT" -> nextState = "SUCCEEDED";
            case "TRANSIENT_DEFINITE_FAILURE" ->
                    nextState = attemptNo >= maxAttempts ? "EXHAUSTED" : "SCHEDULED";
            case "PERMANENT_FAILURE" -> nextState = "EXHAUSTED";
            case "AMBIGUOUS" -> nextState = "UNKNOWN";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported outcome.");
        }
        jdbc.update("""
            UPDATE sb_notification_retry_attempts
            SET outcome=?, safe_error=?, finished_at=NOW()
            WHERE job_id=? AND attempt_no=?
            """, outcome, safeError, id, attemptNo);
        jdbc.update("""
            UPDATE sb_notification_retry_jobs
            SET state=?, failure_category=?, next_attempt_at=COALESCE(?, next_attempt_at),
                last_error=?, lease_token=NULL, lease_owner=NULL, lease_until=NULL, updated_at=NOW()
            WHERE id=?
            """, nextState, outcome, nextAttemptAt == null ? null : java.sql.Timestamp.from(nextAttemptAt),
                safeError, id);
    }

    @Transactional
    int markExpiredClaimsUnknown() {
        jdbc.update("""
            UPDATE sb_notification_retry_attempts a
            SET outcome='LEASE_EXPIRED_UNKNOWN',
                safe_error='Worker lease expired; delivery outcome requires reconciliation.',
                finished_at=NOW()
            FROM sb_notification_retry_jobs j
            WHERE a.job_id=j.id AND a.attempt_no=j.attempt_count
              AND j.state='CLAIMED' AND j.lease_until < NOW()
            """);
        return jdbc.update("""
            UPDATE sb_notification_retry_jobs
            SET state='UNKNOWN', failure_category='LEASE_EXPIRED_UNKNOWN',
                last_error='Worker lease expired; reconcile provider outcome before retry.',
                lease_token=NULL, lease_owner=NULL, lease_until=NULL, updated_at=NOW()
            WHERE state='CLAIMED' AND lease_until < NOW()
            """);
    }

    List<RetryJobView> findJobs(String state, int limit) {
        if (state == null || state.isBlank()) {
            return jdbc.query("""
                SELECT id, source_dispatch_event_id, state, failure_category,
                       attempt_count, max_attempts, next_attempt_at, last_error
                FROM sb_notification_retry_jobs ORDER BY updated_at DESC LIMIT ?
                """, this::mapView, limit);
        }
        return jdbc.query("""
            SELECT id, source_dispatch_event_id, state, failure_category,
                   attempt_count, max_attempts, next_attempt_at, last_error
            FROM sb_notification_retry_jobs WHERE state=? ORDER BY updated_at DESC LIMIT ?
            """, this::mapView, state, limit);
    }

    List<RetryAttemptView> findAttempts(long id) {
        return jdbc.query("""
            SELECT attempt_no, worker_id, outcome, safe_error, started_at, finished_at
            FROM sb_notification_retry_attempts WHERE job_id=? ORDER BY attempt_no
            """, (rs, n) -> new RetryAttemptView(
                rs.getInt("attempt_no"), rs.getString("worker_id"), rs.getString("outcome"),
                rs.getString("safe_error"), rs.getTimestamp("started_at").toInstant(),
                rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant()), id);
    }

    int cancel(long id) {
        return jdbc.update("""
            UPDATE sb_notification_retry_jobs
            SET state='CANCELLED', lease_token=NULL, lease_owner=NULL, lease_until=NULL, updated_at=NOW()
            WHERE id=? AND state='SCHEDULED'
            """, id);
    }

    private RetryJobView mapView(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new RetryJobView(rs.getLong("id"), rs.getString("source_dispatch_event_id"),
                rs.getString("state"), rs.getString("failure_category"), rs.getInt("attempt_count"),
                rs.getInt("max_attempts"), rs.getTimestamp("next_attempt_at").toInstant(),
                rs.getString("last_error"));
    }
}

@Service
class NotificationRetryService {
    private final RetryJobRepository repository;
    private final int maxAttempts;
    private final long baseDelaySeconds;
    private final long maxDelaySeconds;
    private final int jitterPercent;

    NotificationRetryService(RetryJobRepository repository,
            @Value("${RETRY_MAX_ATTEMPTS:5}") int maxAttempts,
            @Value("${RETRY_BASE_DELAY_SECONDS:30}") long baseDelaySeconds,
            @Value("${RETRY_MAX_DELAY_SECONDS:3600}") long maxDelaySeconds,
            @Value("${RETRY_JITTER_PERCENT:20}") int jitterPercent) {
        this.repository = repository;
        this.maxAttempts = Math.max(1, Math.min(maxAttempts, 20));
        this.baseDelaySeconds = Math.max(1, baseDelaySeconds);
        this.maxDelaySeconds = Math.max(this.baseDelaySeconds, maxDelaySeconds);
        this.jitterPercent = Math.max(0, Math.min(jitterPercent, 50));
    }

    void initialize() {
        repository.initializeSchema();
    }

    void schedule(ScheduleRetryRequest request) {
        if (!"TRANSIENT_DEFINITE_FAILURE".equals(request.failureDisposition())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Only a confirmed transient failure with no delivery may be scheduled.");
        }
        if (repository.create(request.sourceDispatchEventId(), request.idempotencyKeyHash(), maxAttempts) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A retry job already exists for this event.");
        }
    }

    List<RetryClaim> claim(String worker, int limit, int leaseSeconds) {
        return repository.claimDue(worker, Math.min(limit, 100), Math.min(leaseSeconds, 900));
    }

    void report(long id, UUID token, String worker, RetryResultRequest request) {
        Instant next = "TRANSIENT_DEFINITE_FAILURE".equals(request.outcome())
                ? Instant.now().plusSeconds(backoffWithJitter(request.attemptNumberHint()))
                : null;
        repository.complete(id, token, worker, request.outcome(), sanitize(request.safeError()), next);
    }

    private long backoffWithJitter(Integer attemptHint) {
        int exponent = Math.max(0, Math.min((attemptHint == null ? 1 : attemptHint) - 1, 20));
        long exponential;
        try {
            exponential = Math.multiplyExact(baseDelaySeconds, 1L << exponent);
        } catch (ArithmeticException ex) {
            exponential = maxDelaySeconds;
        }
        long bounded = Math.min(exponential, maxDelaySeconds);
        long spread = bounded * jitterPercent / 100;
        return Math.max(1, bounded + (spread == 0 ? 0 :
                ThreadLocalRandom.current().nextLong(-spread, spread + 1)));
    }

    private String sanitize(String value) {
        if (value == null || value.isBlank()) return null;
        String cleaned = value.replaceAll("[\\r\\n\\t]", " ").replaceAll("(?i)(password|token|secret)=\\S+", "$1=[REDACTED]");
        return cleaned.substring(0, Math.min(cleaned.length(), 500));
    }
}

@RestController
@RequestMapping("/api/notification-retries")
class NotificationRetryController {
    private final NotificationRetryService service;
    private final RetryJobRepository repository;

    NotificationRetryController(NotificationRetryService service, RetryJobRepository repository) {
        this.service = service;
        this.repository = repository;
    }

    @PostMapping("/jobs")
    @ResponseStatus(HttpStatus.CREATED)
    MapResponse schedule(@Valid @RequestBody ScheduleRetryRequest request) {
        service.schedule(request);
        return new MapResponse("scheduled", "Retry job created.");
    }

    @GetMapping("/jobs")
    List<RetryJobView> list(@RequestParam(required = false) String state,
                            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return repository.findJobs(state, limit);
    }

    @PostMapping("/claim")
    List<RetryClaim> claim(@Valid @RequestBody ClaimRequest request) {
        return service.claim(request.workerId(), request.limit(), request.leaseSeconds());
    }

    @PostMapping("/jobs/{id}/result")
    MapResponse result(@PathVariable long id,
                       @RequestHeader("X-Worker-Id") @NotBlank String worker,
                       @RequestHeader("X-Lease-Token") UUID token,
                       @Valid @RequestBody RetryResultRequest request) {
        service.report(id, token, worker, request);
        return new MapResponse("recorded", "Worker outcome recorded.");
    }

    @GetMapping("/jobs/{id}/attempts")
    List<RetryAttemptView> attempts(@PathVariable long id) {
        return repository.findAttempts(id);
    }

    @PostMapping("/jobs/{id}/cancel")
    MapResponse cancel(@PathVariable long id) {
        if (repository.cancel(id) != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only a scheduled job can be cancelled.");
        }
        return new MapResponse("cancelled", "Retry job cancelled.");
    }

    @PostMapping("/sweep-expired")
    MapResponse sweepExpired() {
        int count = repository.markExpiredClaimsUnknown();
        return new MapResponse("unknown", count + " expired claim(s) moved to UNKNOWN for reconciliation.");
    }
}

@Service
@ConditionalOnProperty(name = "RETRY_SCHEDULER_ENABLED", havingValue = "true")
class RetryLeaseSweeper {
    private final RetryJobRepository repository;

    RetryLeaseSweeper(RetryJobRepository repository) {
        this.repository = repository;
    }

    @Scheduled(fixedDelayString = "${RETRY_SCHEDULER_SWEEP_MS:30000}")
    public void sweepExpiredLeases() {
        repository.markExpiredClaimsUnknown();
    }
}

record ScheduleRetryRequest(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,160}") String sourceDispatchEventId,
        @NotBlank @Pattern(regexp = "[a-fA-F0-9]{64}") String idempotencyKeyHash,
        @NotBlank String failureDisposition) {}

record ClaimRequest(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,120}") String workerId,
        @Min(1) @Max(100) int limit,
        @Min(30) @Max(900) int leaseSeconds) {}

record RetryResultRequest(
        @NotBlank @Pattern(regexp = "SENT|TRANSIENT_DEFINITE_FAILURE|PERMANENT_FAILURE|AMBIGUOUS") String outcome,
        @Min(1) @Max(20) Integer attemptNumberHint,
        String safeError) {}

record RetryClaim(long id, String sourceDispatchEventId, String idempotencyKeyHash,
                  int attemptNumber, int maxAttempts, UUID leaseToken, Instant leaseUntil) {}
record RetryJobView(long id, String sourceDispatchEventId, String state, String failureCategory,
                    int attemptCount, int maxAttempts, Instant nextAttemptAt, String lastError) {}
record RetryAttemptView(int attemptNumber, String workerId, String outcome, String safeError,
                        Instant startedAt, Instant finishedAt) {}
record MapResponse(String status, String message) {}
