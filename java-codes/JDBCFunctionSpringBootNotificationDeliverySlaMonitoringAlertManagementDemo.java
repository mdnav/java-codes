/*
 * Program 256: Notification Delivery SLA Monitoring and Alert Management
 *
 * Java 17+ | Spring Boot 3.x | Spring JDBC | PostgreSQL | Spring Security
 *
 * Monitors workflow records created by Program 254 and raises durable alerts
 * when a workflow remains in an operationally significant state beyond its
 * configured threshold. It does not send notifications or mutate workflow
 * delivery state. Alert acknowledgement and resolution are separate actions.
 *
 * SLA clock uses workflow created_at for end-to-end age. Configure thresholds
 * per workflow state; SENT and CANCELLED are terminal and are not overdue.
 * UNKNOWN is treated as a high-priority reconciliation alert, not a retry.
 *
 * Configure APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD_BCRYPT.
 * GET  /api/notification-sla/policies
 * PUT  /api/notification-sla/policies
 * POST /api/notification-sla/evaluate
 * GET  /api/notification-sla/dashboard
 * GET  /api/notification-sla/alerts?status=OPEN&limit=50
 * POST /api/notification-sla/alerts/{id}/acknowledge
 * POST /api/notification-sla/alerts/{id}/resolve
 *
 * Production: use versioned migrations, role-separated access, alert delivery
 * adapters, tenant scoping, retention policy, and monitoring of this monitor.
 */
package demo.notifications.sla;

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
public class JDBCFunctionSpringBootNotificationDeliverySlaMonitoringAlertManagementDemo {
    public static void main(String[] args) {
        SpringApplication.run(
            JDBCFunctionSpringBootNotificationDeliverySlaMonitoringAlertManagementDemo.class, args);
    }
}

@Configuration
class NotificationSlaSecurityConfiguration {
    @Bean
    PasswordEncoder notificationSlaPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService notificationSlaUsers(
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
    SecurityFilterChain notificationSlaSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth.anyRequest().hasRole("OPERATOR"))
            .httpBasic(Customizer.withDefaults()).build();
    }
}

@Repository
class NotificationSlaRepository {
    private final JdbcTemplate jdbc;

    NotificationSlaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_sla_policies (
              workflow_state VARCHAR(32) PRIMARY KEY,
              threshold_minutes INTEGER NOT NULL CHECK (threshold_minutes BETWEEN 1 AND 10080),
              severity VARCHAR(12) NOT NULL CHECK (severity IN ('LOW','MEDIUM','HIGH','CRITICAL')),
              enabled BOOLEAN NOT NULL DEFAULT TRUE,
              updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
            )
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS sb_notification_sla_alerts (
              id BIGSERIAL PRIMARY KEY,
              workflow_id BIGINT NOT NULL,
              workflow_state VARCHAR(32) NOT NULL,
              alert_type VARCHAR(40) NOT NULL,
              severity VARCHAR(12) NOT NULL,
              status VARCHAR(16) NOT NULL CHECK (status IN ('OPEN','ACKNOWLEDGED','RESOLVED')),
              threshold_minutes INTEGER NOT NULL,
              observed_age_minutes BIGINT NOT NULL,
              summary VARCHAR(500) NOT NULL,
              acknowledged_by VARCHAR(120),
              acknowledged_at TIMESTAMPTZ,
              resolved_by VARCHAR(120),
              resolved_at TIMESTAMPTZ,
              resolution_note VARCHAR(500),
              created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
              updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
              UNIQUE(workflow_id,alert_type)
            )
            """);
        jdbc.execute("""
            CREATE INDEX IF NOT EXISTS ix_sb_notification_sla_alert_status
            ON sb_notification_sla_alerts(status,severity,created_at DESC)
            """);
        jdbc.update("""
            INSERT INTO sb_notification_sla_policies
              (workflow_state,threshold_minutes,severity)
            VALUES ('ROUTING_REQUIRED',5,'MEDIUM'),
                   ('READY',10,'MEDIUM'),
                   ('CLAIMED',15,'HIGH'),
                   ('RETRY_REQUIRED',30,'HIGH'),
                   ('DEAD_LETTER_REQUIRED',5,'HIGH'),
                   ('UNKNOWN',1,'CRITICAL')
            ON CONFLICT (workflow_state) DO NOTHING
            """);
    }

    List<SlaPolicy> policies() {
        return jdbc.query("""
            SELECT workflow_state,threshold_minutes,severity,enabled,updated_at
            FROM sb_notification_sla_policies ORDER BY workflow_state
            """, (rs,row) -> new SlaPolicy(rs.getString("workflow_state"),
                rs.getInt("threshold_minutes"),rs.getString("severity"),
                rs.getBoolean("enabled"),rs.getTimestamp("updated_at").toInstant()));
    }

    @Transactional
    void updatePolicy(PolicyRequest request) {
        jdbc.update("""
            INSERT INTO sb_notification_sla_policies
              (workflow_state,threshold_minutes,severity,enabled,updated_at)
            VALUES (?,?,?,?,NOW())
            ON CONFLICT (workflow_state) DO UPDATE SET
              threshold_minutes=EXCLUDED.threshold_minutes,
              severity=EXCLUDED.severity,enabled=EXCLUDED.enabled,updated_at=NOW()
            """,request.workflowState(),request.thresholdMinutes(),request.severity(),request.enabled());
    }

    @Transactional
    int evaluate() {
        List<OverdueWorkflow> overdue = jdbc.query("""
            SELECT w.id,w.state,p.threshold_minutes,p.severity,
                   FLOOR(EXTRACT(EPOCH FROM (NOW()-w.created_at))/60)::BIGINT AS age_minutes
            FROM sb_notification_delivery_workflows w
            JOIN sb_notification_sla_policies p ON p.workflow_state=w.state AND p.enabled=TRUE
            WHERE w.state NOT IN ('SENT','CANCELLED')
              AND w.created_at < NOW()-(p.threshold_minutes * INTERVAL '1 minute')
            ORDER BY w.created_at
            LIMIT 1000
            """, (rs,row) -> new OverdueWorkflow(rs.getLong("id"),rs.getString("state"),
                rs.getInt("threshold_minutes"),rs.getString("severity"),rs.getLong("age_minutes")));

        int createdOrUpdated = 0;
        for (OverdueWorkflow item : overdue) {
            String type = "SLA_" + item.state();
            int changed = jdbc.update("""
                INSERT INTO sb_notification_sla_alerts
                  (workflow_id,workflow_state,alert_type,severity,status,
                   threshold_minutes,observed_age_minutes,summary)
                VALUES (?,?,?,?,'OPEN',?,?,?)
                ON CONFLICT (workflow_id,alert_type) DO UPDATE SET
                  workflow_state=EXCLUDED.workflow_state,
                  severity=EXCLUDED.severity,
                  threshold_minutes=EXCLUDED.threshold_minutes,
                  observed_age_minutes=EXCLUDED.observed_age_minutes,
                  summary=EXCLUDED.summary,
                  status=CASE WHEN sb_notification_sla_alerts.status='RESOLVED'
                              THEN 'OPEN' ELSE sb_notification_sla_alerts.status END,
                  updated_at=NOW()
                """,item.workflowId(),item.state(),type,item.severity(),item.thresholdMinutes(),
                item.ageMinutes(),"Workflow " + item.workflowId() + " remains in " + item.state()
                    + " for " + item.ageMinutes() + " minutes.");
            createdOrUpdated += changed;
        }
        return createdOrUpdated;
    }

    Dashboard dashboard() {
        Map<String,Object> row = jdbc.queryForMap("""
            SELECT COUNT(*) AS total,
              COUNT(*) FILTER (WHERE status='OPEN') AS open_count,
              COUNT(*) FILTER (WHERE status='ACKNOWLEDGED') AS acknowledged_count,
              COUNT(*) FILTER (WHERE status='RESOLVED') AS resolved_count,
              COUNT(*) FILTER (WHERE severity='CRITICAL' AND status<>'RESOLVED') AS critical_count,
              COUNT(*) FILTER (WHERE severity='HIGH' AND status<>'RESOLVED') AS high_count
            FROM sb_notification_sla_alerts
            """);
        return new Dashboard(n(row,"total"),n(row,"open_count"),n(row,"acknowledged_count"),
            n(row,"resolved_count"),n(row,"critical_count"),n(row,"high_count"),Instant.now());
    }

    List<SlaAlert> alerts(String status,int limit) {
        return jdbc.query("""
            SELECT id,workflow_id,workflow_state,alert_type,severity,status,
                   threshold_minutes,observed_age_minutes,summary,acknowledged_by,
                   acknowledged_at,resolved_by,resolved_at,resolution_note,created_at,updated_at
            FROM sb_notification_sla_alerts
            WHERE (? IS NULL OR status=?)
            ORDER BY CASE severity WHEN 'CRITICAL' THEN 1 WHEN 'HIGH' THEN 2
                                   WHEN 'MEDIUM' THEN 3 ELSE 4 END,created_at DESC
            LIMIT ?
            """,(rs,row) -> mapAlert(rs),status,status,limit);
    }

    @Transactional
    SlaAlert acknowledge(long id,ActorRequest request) {
        Map<String,Object> row = lockAlert(id);
        String status = (String)row.get("status");
        if ("RESOLVED".equals(status))
            throw conflict("Resolved alerts cannot be acknowledged.");
        jdbc.update("""
            UPDATE sb_notification_sla_alerts
            SET status='ACKNOWLEDGED',acknowledged_by=?,acknowledged_at=NOW(),updated_at=NOW()
            WHERE id=?
            """,request.actor(),id);
        return getAlert(id);
    }

    @Transactional
    SlaAlert resolve(long id,ResolveRequest request) {
        lockAlert(id);
        jdbc.update("""
            UPDATE sb_notification_sla_alerts
            SET status='RESOLVED',resolved_by=?,resolved_at=NOW(),
                resolution_note=?,updated_at=NOW()
            WHERE id=?
            """,request.actor(),safe(request.note()),id);
        return getAlert(id);
    }

    private Map<String,Object> lockAlert(long id) {
        List<Map<String,Object>> rows = jdbc.queryForList(
            "SELECT id,status FROM sb_notification_sla_alerts WHERE id=? FOR UPDATE",id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Alert not found.");
        return rows.get(0);
    }

    private SlaAlert getAlert(long id) {
        List<SlaAlert> rows = jdbc.query("""
            SELECT id,workflow_id,workflow_state,alert_type,severity,status,
                   threshold_minutes,observed_age_minutes,summary,acknowledged_by,
                   acknowledged_at,resolved_by,resolved_at,resolution_note,created_at,updated_at
            FROM sb_notification_sla_alerts WHERE id=?
            """,(rs,row) -> mapAlert(rs),id);
        return rows.get(0);
    }

    private SlaAlert mapAlert(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new SlaAlert(rs.getLong("id"),rs.getLong("workflow_id"),
            rs.getString("workflow_state"),rs.getString("alert_type"),rs.getString("severity"),
            rs.getString("status"),rs.getInt("threshold_minutes"),rs.getLong("observed_age_minutes"),
            rs.getString("summary"),rs.getString("acknowledged_by"),
            instant(rs,"acknowledged_at"),rs.getString("resolved_by"),instant(rs,"resolved_at"),
            rs.getString("resolution_note"),rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("updated_at").toInstant());
    }

    private Instant instant(java.sql.ResultSet rs,String column) throws java.sql.SQLException {
        return rs.getTimestamp(column)==null?null:rs.getTimestamp(column).toInstant();
    }

    private long n(Map<String,Object> row,String key) {
        return ((Number)row.get(key)).longValue();
    }

    private String safe(String value) {
        if (value==null) return null;
        String cleaned=value.replaceAll("[\\r\\n\\t]"," ")
            .replaceAll("(?i)(password|token|secret|authorization)=\\S+","$1=[REDACTED]");
        return cleaned.substring(0,Math.min(cleaned.length(),500));
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT,message);
    }

    private record OverdueWorkflow(long workflowId,String state,int thresholdMinutes,
                                   String severity,long ageMinutes) {}
}

@Service
class NotificationSlaService {
    private final NotificationSlaRepository repository;

    NotificationSlaService(NotificationSlaRepository repository) {
        this.repository=repository;
    }

    @PostConstruct
    void initialize() { repository.initialize(); }

    List<SlaPolicy> policies() { return repository.policies(); }
    void updatePolicy(PolicyRequest request) { repository.updatePolicy(request); }
    int evaluate() { return repository.evaluate(); }
    Dashboard dashboard() { return repository.dashboard(); }
    List<SlaAlert> alerts(String status,int limit) { return repository.alerts(status,limit); }
    SlaAlert acknowledge(long id,ActorRequest request) { return repository.acknowledge(id,request); }
    SlaAlert resolve(long id,ResolveRequest request) { return repository.resolve(id,request); }
}

@RestController
@RequestMapping("/api/notification-sla")
class NotificationSlaController {
    private final NotificationSlaService service;

    NotificationSlaController(NotificationSlaService service) { this.service=service; }

    @GetMapping("/policies")
    List<SlaPolicy> policies() { return service.policies(); }

    @PutMapping("/policies")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updatePolicy(@Valid @RequestBody PolicyRequest request) {
        service.updatePolicy(request);
    }

    @PostMapping("/evaluate")
    Map<String,Integer> evaluate() {
        return Map.of("alertsCreatedOrUpdated",service.evaluate());
    }

    @GetMapping("/dashboard")
    Dashboard dashboard() { return service.dashboard(); }

    @GetMapping("/alerts")
    List<SlaAlert> alerts(
        @RequestParam(required=false) @Pattern(regexp="OPEN|ACKNOWLEDGED|RESOLVED") String status,
        @RequestParam(defaultValue="50") @Min(1) @Max(200) int limit) {
        return service.alerts(status,limit);
    }

    @PostMapping("/alerts/{id}/acknowledge")
    SlaAlert acknowledge(@PathVariable @Min(1) long id,
                         @Valid @RequestBody ActorRequest request) {
        return service.acknowledge(id,request);
    }

    @PostMapping("/alerts/{id}/resolve")
    SlaAlert resolve(@PathVariable @Min(1) long id,
                     @Valid @RequestBody ResolveRequest request) {
        return service.resolve(id,request);
    }
}

record SlaPolicy(String workflowState,int thresholdMinutes,String severity,
                 boolean enabled,Instant updatedAt) {}

record PolicyRequest(
    @NotBlank @Pattern(regexp="ROUTING_REQUIRED|READY|CLAIMED|RETRY_REQUIRED|DEAD_LETTER_REQUIRED|UNKNOWN")
      String workflowState,
    @Min(1) @Max(10080) int thresholdMinutes,
    @NotBlank @Pattern(regexp="LOW|MEDIUM|HIGH|CRITICAL") String severity,
    boolean enabled) {}

record Dashboard(long total,long open,long acknowledged,long resolved,
                 long criticalUnresolved,long highUnresolved,Instant generatedAt) {}

record SlaAlert(long id,long workflowId,String workflowState,String alertType,String severity,
    String status,int thresholdMinutes,long observedAgeMinutes,String summary,
    String acknowledgedBy,Instant acknowledgedAt,String resolvedBy,Instant resolvedAt,
    String resolutionNote,Instant createdAt,Instant updatedAt) {}

record ActorRequest(
    @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,120}") String actor) {}

record ResolveRequest(
    @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,120}") String actor,
    @NotBlank @Size(max=500) String note) {}
