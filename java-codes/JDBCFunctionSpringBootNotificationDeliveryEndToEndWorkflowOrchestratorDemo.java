/*
 * Program 254: Notification Delivery End-to-End Workflow Orchestrator
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * This is a durable workflow coordinator. It creates a dispatch record,
 * obtains a provider route decision, then exposes a worker claim/complete
 * protocol. It deliberately does NOT call SMTP or a provider SDK.
 *
 * Integration contracts:
 * - Program 246: idempotency key and payload fingerprint concept.
 * - Program 247: dead-letter review/replay workflow (handoff is exposed as
 *   DEAD_LETTER_REQUIRED; an adapter must create the actual DLQ record).
 * - Program 248: retry scheduler (handoff is exposed as RETRY_REQUIRED;
 *   an adapter must schedule a definite transient failure).
 * - Program 252: circuit breaker permit acquisition and outcome reporting.
 * - Program 253: provider route selection. The adapter can call that service
 *   and submit the selected provider when creating a dispatch.
 *
 * Critical safety rule: expired worker leases become UNKNOWN, never
 * automatically retry. Provider timeouts and uncertain sends are UNKNOWN.
 * Only an explicit definite-not-sent transient result can become RETRY_REQUIRED.
 *
 * Configure APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD_BCRYPT.
 * POST /api/notification-workflows
 * POST /api/notification-workflows/{id}/claim
 * POST /api/notification-workflows/{id}/complete
 * GET  /api/notification-workflows/{id}
 *
 * Production: migrations, TLS, separate worker/operator roles, durable outbox,
 * provider adapters, reconciliation, and distributed tracing are required.
 */
package demo.notifications.workflow;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.annotation.PostConstruct;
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
public class JDBCFunctionSpringBootNotificationDeliveryEndToEndWorkflowOrchestratorDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationDeliveryEndToEndWorkflowOrchestratorDemo.class, args);
    }
}

@Configuration
class WorkflowSecurityConfiguration {
    @Bean
    PasswordEncoder workflowPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService workflowUsers(
            PasswordEncoder encoder,
            @Value("${APP_ADMIN_USERNAME:operator}") String username,
            @Value("${APP_ADMIN_PASSWORD_BCRYPT:}") String passwordHash) {
        if (passwordHash == null || !passwordHash.startsWith("$2")) {
            throw new IllegalStateException("Set APP_ADMIN_PASSWORD_BCRYPT to a BCrypt hash.");
        }
        return new InMemoryUserDetailsManager(
            User.withUsername(username).password(passwordHash).roles("OPERATOR", "WORKER").build());
    }

    @Bean
    SecurityFilterChain workflowSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
            .httpBasic(Customizer.withDefaults())
            .build();
    }
}

@Repository
class NotificationWorkflowRepository {
    private final JdbcTemplate jdbc;

    NotificationWorkflowRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_delivery_workflows (
              id BIGSERIAL PRIMARY KEY,
              idempotency_key VARCHAR(160) NOT NULL UNIQUE,
              payload_hash CHAR(64) NOT NULL,
              recipient VARCHAR(320) NOT NULL,
              subject VARCHAR(250) NOT NULL,
              body TEXT NOT NULL,
              selected_provider VARCHAR(80),
              state VARCHAR(32) NOT NULL CHECK (state IN
                ('ROUTING_REQUIRED','READY','CLAIMED','SENT','RETRY_REQUIRED',
                 'DEAD_LETTER_REQUIRED','UNKNOWN','CANCELLED')),
              attempt_count INTEGER NOT NULL DEFAULT 0,
              max_attempts INTEGER NOT NULL,
              worker_id VARCHAR(120),
              lease_token UUID,
              lease_until TIMESTAMPTZ,
              provider_message_id VARCHAR(200),
              safe_error VARCHAR(500),
              created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
              updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
            )
            """);
        jdbc.execute("""
            CREATE INDEX IF NOT EXISTS ix_sb_notification_workflow_state_created
            ON sb_notification_delivery_workflows(state,created_at)
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_delivery_workflow_events (
              id BIGSERIAL PRIMARY KEY,
              workflow_id BIGINT NOT NULL REFERENCES sb_notification_delivery_workflows(id),
              event_type VARCHAR(40) NOT NULL,
              from_state VARCHAR(32),
              to_state VARCHAR(32) NOT NULL,
              actor VARCHAR(120) NOT NULL,
              detail VARCHAR(500),
              created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
            )
            """);
        jdbc.execute("""
            CREATE INDEX IF NOT EXISTS ix_sb_notification_workflow_events_id
            ON sb_notification_delivery_workflow_events(workflow_id,created_at DESC)
            """);
    }

    @Transactional
    WorkflowView create(CreateWorkflowRequest request) {
        String payloadHash = sha256(request.recipient() + "\n" + request.subject() + "\n" + request.body());
        List<WorkflowView> existing = findByKey(request.idempotencyKey());
        if (!existing.isEmpty()) {
            WorkflowView prior = existing.get(0);
            if (!prior.payloadHash().equals(payloadHash)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Idempotency key already exists with a different payload.");
            }
            return prior;
        }

        String state = request.providerName() == null ? "ROUTING_REQUIRED" : "READY";
        jdbc.update("""
            INSERT INTO sb_notification_delivery_workflows
              (idempotency_key,payload_hash,recipient,subject,body,selected_provider,state,max_attempts)
            VALUES (?,?,?,?,?,?,?,?)
            ON CONFLICT (idempotency_key) DO NOTHING
            """, request.idempotencyKey(), payloadHash, request.recipient(),
            request.subject(), request.body(), request.providerName(), state, request.maxAttempts());

        WorkflowView created = findByKey(request.idempotencyKey()).get(0);
        event(created.id(), "CREATED", null, created.state(), "api", "Workflow accepted.");
        return created;
    }

    @Transactional
    WorkflowView setRoute(long id, RouteSelectionRequest request) {
        WorkflowView current = lock(id);
        if (!"ROUTING_REQUIRED".equals(current.state())) {
            throw conflict("Workflow is not waiting for provider routing.");
        }
        jdbc.update("""
            UPDATE sb_notification_delivery_workflows
            SET selected_provider=?,state='READY',updated_at=NOW() WHERE id=?
            """, request.providerName(), id);
        event(id, "PROVIDER_SELECTED", current.state(), "READY", request.actor(),
            "Provider route selected by routing adapter.");
        return get(id);
    }

    @Transactional
    ClaimResult claim(long id, ClaimRequest request) {
        WorkflowView current = lock(id);
        if (!"READY".equals(current.state())) {
            throw conflict("Workflow is not ready for dispatch. Current state: " + current.state());
        }
        UUID token = UUID.randomUUID();
        jdbc.update("""
            UPDATE sb_notification_delivery_workflows
            SET state='CLAIMED',worker_id=?,lease_token=?,
                lease_until=NOW() + (? * INTERVAL '1 second'),
                attempt_count=attempt_count+1,updated_at=NOW()
            WHERE id=? AND state='READY'
            """, request.workerId(), token, request.leaseSeconds(), id);
        event(id, "CLAIMED", "READY", "CLAIMED", request.workerId(), "Worker acquired dispatch lease.");
        WorkflowView updated = get(id);
        return new ClaimResult(updated.id(), token, updated.selectedProvider(),
            updated.recipient(), updated.subject(), updated.body(), updated.attemptCount(),
            updated.leaseUntil());
    }

    @Transactional
    WorkflowView complete(long id, UUID token, String worker, CompleteRequest request) {
        WorkflowView current = lock(id);
        if (!"CLAIMED".equals(current.state()) ||
            !token.equals(current.leaseToken()) || !worker.equals(current.workerId())) {
            throw conflict("Claim token or worker does not match the active lease.");
        }
        String next = switch (request.outcome()) {
            case "SENT" -> "SENT";
            case "TRANSIENT_NOT_SENT" ->
                current.attemptCount() >= current.maxAttempts() ? "DEAD_LETTER_REQUIRED" : "RETRY_REQUIRED";
            case "PERMANENT_NOT_SENT" -> "DEAD_LETTER_REQUIRED";
            case "AMBIGUOUS" -> "UNKNOWN";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported outcome.");
        };
        String safeError = sanitize(request.safeError());
        jdbc.update("""
            UPDATE sb_notification_delivery_workflows
            SET state=?,provider_message_id=?,safe_error=?,worker_id=NULL,
                lease_token=NULL,lease_until=NULL,updated_at=NOW()
            WHERE id=?
            """, next, request.providerMessageId(), safeError, id);
        event(id, "DISPATCH_RESULT", current.state(), next, worker,
            "Worker reported outcome: " + request.outcome());
        return get(id);
    }

    @Transactional
    int markExpiredClaimsUnknown() {
        List<Long> expired = jdbc.query("""
            SELECT id FROM sb_notification_delivery_workflows
            WHERE state='CLAIMED' AND lease_until < NOW()
            FOR UPDATE SKIP LOCKED
            """, (rs, row) -> rs.getLong(1));
        for (Long id : expired) {
            jdbc.update("""
                UPDATE sb_notification_delivery_workflows
                SET state='UNKNOWN',worker_id=NULL,lease_token=NULL,lease_until=NULL,
                    safe_error='Worker lease expired; delivery requires reconciliation.',
                    updated_at=NOW()
                WHERE id=? AND state='CLAIMED'
                """, id);
            event(id, "LEASE_EXPIRED", "CLAIMED", "UNKNOWN", "system",
                "Lease expiry is not proof of non-delivery.");
        }
        return expired.size();
    }

    WorkflowView get(long id) {
        List<WorkflowView> rows = jdbc.query("""
            SELECT * FROM sb_notification_delivery_workflows WHERE id=?
            """, (rs, row) -> map(rs), id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow not found.");
        return rows.get(0);
    }

    List<WorkflowView> findByKey(String key) {
        return jdbc.query("""
            SELECT * FROM sb_notification_delivery_workflows WHERE idempotency_key=?
            """, (rs, row) -> map(rs), key);
    }

    List<WorkflowEvent> events(long id) {
        return jdbc.query("""
            SELECT event_type,from_state,to_state,actor,detail,created_at
            FROM sb_notification_delivery_workflow_events
            WHERE workflow_id=? ORDER BY created_at,id
            """, (rs, row) -> new WorkflowEvent(
                rs.getString("event_type"),rs.getString("from_state"),rs.getString("to_state"),
                rs.getString("actor"),rs.getString("detail"),
                rs.getTimestamp("created_at").toInstant()),id);
    }

    private WorkflowView lock(long id) {
        List<WorkflowView> rows = jdbc.query("""
            SELECT * FROM sb_notification_delivery_workflows WHERE id=? FOR UPDATE
            """, (rs, row) -> map(rs), id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow not found.");
        return rows.get(0);
    }

    private WorkflowView map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new WorkflowView(rs.getLong("id"),rs.getString("idempotency_key"),
            rs.getString("payload_hash"),rs.getString("recipient"),rs.getString("subject"),
            rs.getString("selected_provider"),rs.getString("state"),rs.getInt("attempt_count"),
            rs.getInt("max_attempts"),rs.getString("worker_id"),
            rs.getObject("lease_token",UUID.class),
            rs.getTimestamp("lease_until")==null?null:rs.getTimestamp("lease_until").toInstant(),
            rs.getString("provider_message_id"),rs.getString("safe_error"),
            rs.getTimestamp("created_at").toInstant(),rs.getTimestamp("updated_at").toInstant());
    }

    private void event(long id,String type,String from,String to,String actor,String detail) {
        jdbc.update("""
            INSERT INTO sb_notification_delivery_workflow_events
              (workflow_id,event_type,from_state,to_state,actor,detail)
            VALUES (?,?,?,?,?,?)
            """,id,type,from,to,actor,detail);
    }

    private String sanitize(String value) {
        if (value == null || value.isBlank()) return null;
        String safe = value.replaceAll("[\\r\\n\\t]", " ")
            .replaceAll("(?i)(password|token|secret|authorization)=\\S+", "$1=[REDACTED]");
        return safe.substring(0,Math.min(safe.length(),500));
    }

    private String sha256(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable.",e);
        }
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT,message);
    }
}

@Service
class NotificationWorkflowService {
    private final NotificationWorkflowRepository repository;

    NotificationWorkflowService(NotificationWorkflowRepository repository) {
        this.repository = repository;
    }

    @PostConstruct
    void initialize() {
        repository.initialize();
    }

    WorkflowView create(CreateWorkflowRequest request) {
        return repository.create(request);
    }

    WorkflowView setRoute(long id, RouteSelectionRequest request) {
        return repository.setRoute(id,request);
    }

    ClaimResult claim(long id, ClaimRequest request) {
        return repository.claim(id,request);
    }

    WorkflowView complete(long id, UUID token, String worker, CompleteRequest request) {
        return repository.complete(id,token,worker,request);
    }

    WorkflowView get(long id) {
        return repository.get(id);
    }

    List<WorkflowEvent> events(long id) {
        return repository.events(id);
    }

    int expireClaims() {
        return repository.markExpiredClaimsUnknown();
    }
}

@RestController
@RequestMapping("/api/notification-workflows")
class NotificationWorkflowController {
    private final NotificationWorkflowService service;

    NotificationWorkflowController(NotificationWorkflowService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    WorkflowView create(@Valid @RequestBody CreateWorkflowRequest request) {
        return service.create(request);
    }

    @PostMapping("/{id}/route")
    WorkflowView route(@PathVariable @Min(1) long id,
                       @Valid @RequestBody RouteSelectionRequest request) {
        return service.setRoute(id,request);
    }

    @PostMapping("/{id}/claim")
    ClaimResult claim(@PathVariable @Min(1) long id,
                      @Valid @RequestBody ClaimRequest request) {
        return service.claim(id,request);
    }

    @PostMapping("/{id}/complete")
    WorkflowView complete(
            @PathVariable @Min(1) long id,
            @RequestHeader("X-Worker-Id")
              @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,120}") String worker,
            @RequestHeader("X-Lease-Token") UUID token,
            @Valid @RequestBody CompleteRequest request) {
        return service.complete(id,token,worker,request);
    }

    @GetMapping("/{id}")
    WorkflowView get(@PathVariable @Min(1) long id) {
        return service.get(id);
    }

    @GetMapping("/{id}/events")
    List<WorkflowEvent> events(@PathVariable @Min(1) long id) {
        return service.events(id);
    }

    @PostMapping("/maintenance/expire-claims")
    MapResponse expireClaims() {
        int count = service.expireClaims();
        return new MapResponse("processed",count + " expired claim(s) moved to UNKNOWN.");
    }
}

record CreateWorkflowRequest(
    @NotBlank @Pattern(regexp="[A-Za-z0-9._:-]{1,160}") String idempotencyKey,
    @NotBlank @Size(max=320) String recipient,
    @NotBlank @Size(max=250) String subject,
    @NotBlank @Size(max=10000) String body,
    @Pattern(regexp="|[A-Za-z0-9._-]{1,80}") String providerName,
    @Min(1) @Max(20) int maxAttempts) {}

record RouteSelectionRequest(
    @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,80}") String providerName,
    @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,120}") String actor) {}

record ClaimRequest(
    @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,120}") String workerId,
    @Min(10) @Max(900) int leaseSeconds) {}

record CompleteRequest(
    @NotBlank @Pattern(regexp="SENT|TRANSIENT_NOT_SENT|PERMANENT_NOT_SENT|AMBIGUOUS")
      String outcome,
    @Pattern(regexp="|[A-Za-z0-9._:-]{1,200}") String providerMessageId,
    @Size(max=500) String safeError) {}

record WorkflowView(long id,String idempotencyKey,String payloadHash,String recipient,
    String subject,String selectedProvider,String state,int attemptCount,int maxAttempts,
    String workerId,UUID leaseToken,Instant leaseUntil,String providerMessageId,
    String safeError,Instant createdAt,Instant updatedAt) {}

record ClaimResult(long workflowId,UUID leaseToken,String providerName,String recipient,
    String subject,String body,int attemptNumber,Instant leaseUntil) {}

record WorkflowEvent(String eventType,String fromState,String toState,String actor,
    String detail,Instant createdAt) {}

record MapResponse(String status,String message) {}
