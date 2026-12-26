/*
 * Program 255: Notification Workflow Administration Dashboard API
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * Operational read/control API for Program 254's workflow tables:
 *   sb_notification_delivery_workflows
 *   sb_notification_delivery_workflow_events
 *
 * This is an API backend for an operator dashboard, not a frontend application.
 * It deliberately excludes message body and recipient from list/detail views.
 *
 * Reconciliation rules:
 *   DELIVERED     -> SENT (operator has external evidence of provider acceptance)
 *   NOT_DELIVERED -> READY (operator has evidence it is safe to retry)
 *   ESCALATE      -> DEAD_LETTER_REQUIRED
 *
 * Never choose NOT_DELIVERED merely because a worker lease expired. Reconcile
 * with provider logs/idempotency evidence first. Actual retry/DLQ handoff still
 * requires the corresponding adapter from Programs 247/248.
 *
 * Configure APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD_BCRYPT.
 * GET  /api/notification-admin/summary
 * GET  /api/notification-admin/workflows?state=UNKNOWN&limit=50&offset=0
 * GET  /api/notification-admin/workflows/{id}
 * GET  /api/notification-admin/workflows/{id}/events
 * POST /api/notification-admin/workflows/{id}/reconcile
 * POST /api/notification-admin/workflows/{id}/cancel
 *
 * Production: use migrations, TLS, separate operator roles, audit retention,
 * and enforce authorization at the organization/tenant boundary.
 */
package demo.notifications.admin;

import java.time.Instant;
import java.util.List;
import java.util.Map;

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
public class JDBCFunctionSpringBootNotificationWorkflowAdministrationDashboardApiDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationWorkflowAdministrationDashboardApiDemo.class, args);
    }
}

@Configuration
class NotificationAdminSecurityConfiguration {
    @Bean
    PasswordEncoder notificationAdminPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService notificationAdminUsers(
            PasswordEncoder encoder,
            @Value("${APP_ADMIN_USERNAME:operator}") String username,
            @Value("${APP_ADMIN_PASSWORD_BCRYPT:}") String passwordHash) {
        if (passwordHash == null || !passwordHash.startsWith("$2")) {
            throw new IllegalStateException("Set APP_ADMIN_PASSWORD_BCRYPT to a BCrypt hash.");
        }
        return new InMemoryUserDetailsManager(
            User.withUsername(username).password(passwordHash).roles("OPERATOR").build());
    }

    @Bean
    SecurityFilterChain notificationAdminSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth.anyRequest().hasRole("OPERATOR"))
            .httpBasic(Customizer.withDefaults())
            .build();
    }
}

@Repository
class NotificationAdminRepository {
    private final JdbcTemplate jdbc;

    NotificationAdminRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    SummaryView summary() {
        Map<String, Object> row = jdbc.queryForMap("""
            SELECT COUNT(*) AS total,
              COUNT(*) FILTER (WHERE state='ROUTING_REQUIRED') AS routing_required,
              COUNT(*) FILTER (WHERE state='READY') AS ready,
              COUNT(*) FILTER (WHERE state='CLAIMED') AS claimed,
              COUNT(*) FILTER (WHERE state='SENT') AS sent,
              COUNT(*) FILTER (WHERE state='RETRY_REQUIRED') AS retry_required,
              COUNT(*) FILTER (WHERE state='DEAD_LETTER_REQUIRED') AS dead_letter_required,
              COUNT(*) FILTER (WHERE state='UNKNOWN') AS unknown,
              COUNT(*) FILTER (WHERE state='CANCELLED') AS cancelled,
              COUNT(*) FILTER (WHERE state='CLAIMED' AND lease_until < NOW()) AS expired_claims,
              COUNT(*) FILTER (WHERE created_at >= NOW()-INTERVAL '24 hours') AS created_24h,
              COUNT(*) FILTER (WHERE updated_at >= NOW()-INTERVAL '24 hours'
                                AND state='SENT') AS sent_24h
            FROM sb_notification_delivery_workflows
            """);
        return new SummaryView(n(row,"total"),n(row,"routing_required"),n(row,"ready"),
            n(row,"claimed"),n(row,"sent"),n(row,"retry_required"),n(row,"dead_letter_required"),
            n(row,"unknown"),n(row,"cancelled"),n(row,"expired_claims"),
            n(row,"created_24h"),n(row,"sent_24h"),Instant.now());
    }

    List<WorkflowAdminRow> list(String state, int limit, int offset) {
        return jdbc.query("""
            SELECT id,idempotency_key,selected_provider,state,attempt_count,max_attempts,
                   worker_id,lease_until,provider_message_id,safe_error,created_at,updated_at
            FROM sb_notification_delivery_workflows
            WHERE (? IS NULL OR state=?)
            ORDER BY updated_at DESC,id DESC LIMIT ? OFFSET ?
            """, (rs,row) -> new WorkflowAdminRow(
                rs.getLong("id"),rs.getString("idempotency_key"),rs.getString("selected_provider"),
                rs.getString("state"),rs.getInt("attempt_count"),rs.getInt("max_attempts"),
                rs.getString("worker_id"),
                rs.getTimestamp("lease_until")==null?null:rs.getTimestamp("lease_until").toInstant(),
                rs.getString("provider_message_id"),rs.getString("safe_error"),
                rs.getTimestamp("created_at").toInstant(),rs.getTimestamp("updated_at").toInstant()),
            state,state,limit,offset);
    }

    WorkflowAdminRow get(long id) {
        List<WorkflowAdminRow> rows = jdbc.query("""
            SELECT id,idempotency_key,selected_provider,state,attempt_count,max_attempts,
                   worker_id,lease_until,provider_message_id,safe_error,created_at,updated_at
            FROM sb_notification_delivery_workflows WHERE id=?
            """, (rs,row) -> new WorkflowAdminRow(
                rs.getLong("id"),rs.getString("idempotency_key"),rs.getString("selected_provider"),
                rs.getString("state"),rs.getInt("attempt_count"),rs.getInt("max_attempts"),
                rs.getString("worker_id"),
                rs.getTimestamp("lease_until")==null?null:rs.getTimestamp("lease_until").toInstant(),
                rs.getString("provider_message_id"),rs.getString("safe_error"),
                rs.getTimestamp("created_at").toInstant(),rs.getTimestamp("updated_at").toInstant()),id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Workflow not found.");
        return rows.get(0);
    }

    List<WorkflowAdminEvent> events(long id) {
        ensureExists(id);
        return jdbc.query("""
            SELECT event_type,from_state,to_state,actor,detail,created_at
            FROM sb_notification_delivery_workflow_events
            WHERE workflow_id=? ORDER BY created_at,id
            """, (rs,row) -> new WorkflowAdminEvent(
                rs.getString("event_type"),rs.getString("from_state"),rs.getString("to_state"),
                rs.getString("actor"),rs.getString("detail"),
                rs.getTimestamp("created_at").toInstant()),id);
    }

    @Transactional
    WorkflowAdminRow reconcile(long id, ReconcileRequest request) {
        Map<String,Object> row = lock(id);
        String current = (String) row.get("state");
        if (!"UNKNOWN".equals(current)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Only UNKNOWN workflows can be reconciled.");
        }
        String next = switch(request.decision()) {
            case "DELIVERED" -> "SENT";
            case "NOT_DELIVERED" -> "READY";
            case "ESCALATE" -> "DEAD_LETTER_REQUIRED";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid reconciliation decision.");
        };
        jdbc.update("""
            UPDATE sb_notification_delivery_workflows
            SET state=?,safe_error=?,provider_message_id=COALESCE(?,provider_message_id),
                updated_at=NOW()
            WHERE id=? AND state='UNKNOWN'
            """,next,safe(request.evidenceSummary()),request.providerMessageId(),id);
        audit(id,"RECONCILED",current,next,request.operator(),
            request.decision()+": "+safe(request.evidenceSummary()));
        return get(id);
    }

    @Transactional
    WorkflowAdminRow cancel(long id, CancelRequest request) {
        Map<String,Object> row = lock(id);
        String current = (String) row.get("state");
        if (!"READY".equals(current) && !"ROUTING_REQUIRED".equals(current)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Only READY or ROUTING_REQUIRED workflows can be cancelled.");
        }
        jdbc.update("""
            UPDATE sb_notification_delivery_workflows
            SET state='CANCELLED',safe_error=?,updated_at=NOW() WHERE id=?
            """,safe(request.reason()),id);
        audit(id,"CANCELLED",current,"CANCELLED",request.operator(),safe(request.reason()));
        return get(id);
    }

    private Map<String,Object> lock(long id) {
        List<Map<String,Object>> rows = jdbc.queryForList(
            "SELECT id,state FROM sb_notification_delivery_workflows WHERE id=? FOR UPDATE",id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Workflow not found.");
        return rows.get(0);
    }

    private void ensureExists(long id) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM sb_notification_delivery_workflows WHERE id=?",Integer.class,id);
        if (count == null || count == 0)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Workflow not found.");
    }

    private void audit(long id,String type,String from,String to,String actor,String detail) {
        jdbc.update("""
            INSERT INTO sb_notification_delivery_workflow_events
              (workflow_id,event_type,from_state,to_state,actor,detail)
            VALUES (?,?,?,?,?,?)
            """,id,type,from,to,actor,detail);
    }

    private long n(Map<String,Object> row,String key) {
        return ((Number)row.get(key)).longValue();
    }

    private String safe(String value) {
        if (value == null || value.isBlank()) return null;
        String cleaned = value.replaceAll("[\\r\\n\\t]"," ")
            .replaceAll("(?i)(password|token|secret|authorization)=\\S+","$1=[REDACTED]");
        return cleaned.substring(0,Math.min(cleaned.length(),500));
    }
}

@Service
class NotificationAdminService {
    private final NotificationAdminRepository repository;

    NotificationAdminService(NotificationAdminRepository repository) {
        this.repository = repository;
    }

    SummaryView summary() { return repository.summary(); }
    List<WorkflowAdminRow> list(String state,int limit,int offset) {
        return repository.list(state,limit,offset);
    }
    WorkflowAdminRow get(long id) { return repository.get(id); }
    List<WorkflowAdminEvent> events(long id) { return repository.events(id); }
    WorkflowAdminRow reconcile(long id,ReconcileRequest request) {
        return repository.reconcile(id,request);
    }
    WorkflowAdminRow cancel(long id,CancelRequest request) {
        return repository.cancel(id,request);
    }
}

@RestController
@RequestMapping("/api/notification-admin")
class NotificationAdminController {
    private final NotificationAdminService service;

    NotificationAdminController(NotificationAdminService service) {
        this.service = service;
    }

    @GetMapping("/summary")
    SummaryView summary() { return service.summary(); }

    @GetMapping("/workflows")
    List<WorkflowAdminRow> list(
            @RequestParam(required=false)
              @Pattern(regexp="ROUTING_REQUIRED|READY|CLAIMED|SENT|RETRY_REQUIRED|DEAD_LETTER_REQUIRED|UNKNOWN|CANCELLED")
              String state,
            @RequestParam(defaultValue="50") @Min(1) @Max(200) int limit,
            @RequestParam(defaultValue="0") @Min(0) @Max(1000000) int offset) {
        return service.list(state,limit,offset);
    }

    @GetMapping("/workflows/{id}")
    WorkflowAdminRow get(@PathVariable @Min(1) long id) {
        return service.get(id);
    }

    @GetMapping("/workflows/{id}/events")
    List<WorkflowAdminEvent> events(@PathVariable @Min(1) long id) {
        return service.events(id);
    }

    @PostMapping("/workflows/{id}/reconcile")
    WorkflowAdminRow reconcile(@PathVariable @Min(1) long id,
                               @Valid @RequestBody ReconcileRequest request) {
        return service.reconcile(id,request);
    }

    @PostMapping("/workflows/{id}/cancel")
    WorkflowAdminRow cancel(@PathVariable @Min(1) long id,
                            @Valid @RequestBody CancelRequest request) {
        return service.cancel(id,request);
    }
}

record SummaryView(long total,long routingRequired,long ready,long claimed,long sent,
    long retryRequired,long deadLetterRequired,long unknown,long cancelled,long expiredClaims,
    long createdLast24Hours,long sentLast24Hours,Instant generatedAt) {}

record WorkflowAdminRow(long id,String idempotencyKey,String selectedProvider,String state,
    int attemptCount,int maxAttempts,String workerId,Instant leaseUntil,
    String providerMessageId,String safeError,Instant createdAt,Instant updatedAt) {}

record WorkflowAdminEvent(String eventType,String fromState,String toState,String actor,
    String detail,Instant createdAt) {}

record ReconcileRequest(
    @NotBlank @Pattern(regexp="DELIVERED|NOT_DELIVERED|ESCALATE") String decision,
    @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,120}") String operator,
    @NotBlank @Size(max=500) String evidenceSummary,
    @Pattern(regexp="|[A-Za-z0-9._:-]{1,200}") String providerMessageId) {}

record CancelRequest(
    @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,120}") String operator,
    @NotBlank @Size(max=500) String reason) {}
