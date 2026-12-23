/*
 * Program 232: Spring Boot PostgreSQL Backup Recovery Compliance Alert Engine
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
 * Evaluates Program 230 compliance snapshots against configurable alert rules.
 * Supports alert creation, deduplication while an alert is active,
 * acknowledgement, resolution, and resolution history.
 *
 * APIs (HTTP Basic authentication):
 *   POST  /api/recovery-compliance-alerts/evaluate/{snapshotId}
 *   GET   /api/recovery-compliance-alerts?status=OPEN&limit=50
 *   GET   /api/recovery-compliance-alerts/{alertId}
 *   POST  /api/recovery-compliance-alerts/{alertId}/acknowledge
 *   POST  /api/recovery-compliance-alerts/{alertId}/resolve
 *   GET   /api/recovery-compliance-alerts/{alertId}/history
 *   GET   /api/recovery-compliance-alerts/rules
 *
 * Existing table:
 *   sb_users(username,password_hash)
 *   sb_recovery_compliance_snapshots (Program 230)
 *
 * Apply the schema at the bottom of this file before starting the app.
 * This demo records alerts in PostgreSQL; it does not send email, SMS,
 * push notifications, or execute remediation actions.
 */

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

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@SpringBootApplication
public class JDBCFunctionSpringBootBackupRecoveryComplianceAlertEngineDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryComplianceAlertEngineDemo.class, args);
    }
}

@Configuration
class RecoveryComplianceAlertSecurityConfiguration {
    @Bean
    UserDetailsService recoveryAlertUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_COMPLIANCE_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryAlertSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-compliance-alerts/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record AlertRule(String code, String severity, String description,
                 boolean enabled, String metric, String comparator,
                 int threshold) {}

record ComplianceAlert(long id, long snapshotId, String ruleCode,
                       String severity, String description, String status,
                       String deduplicationKey, Instant createdAt,
                       String createdBy, String acknowledgedBy,
                       Instant acknowledgedAt, String resolvedBy,
                       Instant resolvedAt, String resolutionNotes) {}

record AlertHistoryEvent(long id, long alertId, String eventType,
                         String actor, String notes, Instant occurredAt) {}

record AlertActionRequest(String notes) {}

@Repository
class RecoveryComplianceAlertRepository {
    private final JdbcTemplate jdbc;

    RecoveryComplianceAlertRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Map<String, Object> snapshot(long id) {
        try {
            return jdbc.queryForMap("""
                    SELECT id,score,label,total_drills,failed_drills,overdue_drills,
                           verification_failures,missing_evidence_drills,
                           checklist_failures,checklist_pending
                    FROM sb_recovery_compliance_snapshots WHERE id=?
                    """, id);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    List<ComplianceAlert> activeByKey(String key) {
        return jdbc.query("""
                SELECT * FROM sb_recovery_compliance_alerts
                WHERE deduplication_key=? AND status IN ('OPEN','ACKNOWLEDGED')
                ORDER BY created_at DESC,id DESC
                """, (rs, row) -> mapAlert(rs), key);
    }

    long create(long snapshotId, AlertRule rule, String key, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO sb_recovery_compliance_alerts
                  (snapshot_id,rule_code,severity,description,status,
                   deduplication_key,created_by)
                VALUES (?,?,?,?,'OPEN',?,?) RETURNING id
                """, Long.class, snapshotId, rule.code(), rule.severity(),
                rule.description(), key, actor);
        if (id == null) throw new IllegalStateException("Alert insert failed.");
        history(id, "CREATED", actor, "Alert generated from compliance snapshot " + snapshotId);
        return id;
    }

    List<ComplianceAlert> list(String status, int limit) {
        if (status == null || status.isBlank()) {
            return jdbc.query("""
                    SELECT * FROM sb_recovery_compliance_alerts
                    ORDER BY created_at DESC,id DESC LIMIT ?
                    """, (rs, row) -> mapAlert(rs), limit);
        }
        return jdbc.query("""
                SELECT * FROM sb_recovery_compliance_alerts
                WHERE status=? ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapAlert(rs), status, limit);
    }

    ComplianceAlert find(long id) {
        List<ComplianceAlert> rows = jdbc.query("""
                SELECT * FROM sb_recovery_compliance_alerts WHERE id=?
                """, (rs, row) -> mapAlert(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    ComplianceAlert transition(long id, String expectedStatus, String newStatus,
                               String actor, String notes) {
        int updated;
        if ("ACKNOWLEDGED".equals(newStatus)) {
            updated = jdbc.update("""
                    UPDATE sb_recovery_compliance_alerts
                    SET status='ACKNOWLEDGED',acknowledged_by=?,acknowledged_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='OPEN'
                    """, actor, id);
        } else {
            updated = jdbc.update("""
                    UPDATE sb_recovery_compliance_alerts
                    SET status='RESOLVED',resolved_by=?,resolved_at=CURRENT_TIMESTAMP,
                        resolution_notes=?
                    WHERE id=? AND status IN ('OPEN','ACKNOWLEDGED')
                    """, actor, notes, id);
        }
        if (updated == 0) {
            ComplianceAlert current = find(id);
            if (current == null) throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Alert not found.");
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Alert is not in a state that permits this transition.");
        }
        history(id, newStatus, actor, notes == null ? "" : notes);
        return find(id);
    }

    void history(long alertId, String event, String actor, String notes) {
        jdbc.update("""
                INSERT INTO sb_recovery_compliance_alert_history
                  (alert_id,event_type,actor,notes)
                VALUES (?,?,?,?)
                """, alertId, event, actor, notes);
    }

    List<AlertHistoryEvent> historyFor(long alertId) {
        return jdbc.query("""
                SELECT id,alert_id,event_type,actor,notes,occurred_at
                FROM sb_recovery_compliance_alert_history
                WHERE alert_id=? ORDER BY occurred_at,id
                """, (rs, row) -> new AlertHistoryEvent(
                rs.getLong("id"), rs.getLong("alert_id"), rs.getString("event_type"),
                rs.getString("actor"), rs.getString("notes"),
                rs.getTimestamp("occurred_at").toInstant()), alertId);
    }

    private ComplianceAlert mapAlert(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new ComplianceAlert(
                rs.getLong("id"), rs.getLong("snapshot_id"), rs.getString("rule_code"),
                rs.getString("severity"), rs.getString("description"),
                rs.getString("status"), rs.getString("deduplication_key"),
                rs.getTimestamp("created_at").toInstant(), rs.getString("created_by"),
                rs.getString("acknowledged_by"), instant(rs.getTimestamp("acknowledged_at")),
                rs.getString("resolved_by"), instant(rs.getTimestamp("resolved_at")),
                rs.getString("resolution_notes"));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}

@Service
class RecoveryComplianceAlertService {
    private final RecoveryComplianceAlertRepository repository;

    private static final List<AlertRule> RULES = List.of(
            new AlertRule("SCORE_CRITICAL", "CRITICAL",
                    "Compliance score is below the critical threshold.",
                    true, "score", "LT", 50),
            new AlertRule("SCORE_WARNING", "HIGH",
                    "Compliance score is below the warning threshold.",
                    true, "score", "LT", 70),
            new AlertRule("DRILL_FAILURE", "HIGH",
                    "One or more recovery drills failed.", true,
                    "failed_drills", "GT", 0),
            new AlertRule("DRILL_OVERDUE", "HIGH",
                    "One or more recovery drills are overdue.", true,
                    "overdue_drills", "GT", 0),
            new AlertRule("VERIFICATION_FAILURE", "CRITICAL",
                    "One or more recovery drill verifications failed.", true,
                    "verification_failures", "GT", 0),
            new AlertRule("EVIDENCE_MISSING", "HIGH",
                    "One or more drills have no registered evidence.", true,
                    "missing_evidence_drills", "GT", 0),
            new AlertRule("CHECKLIST_FAILURE", "HIGH",
                    "One or more checklist items failed.", true,
                    "checklist_failures", "GT", 0)
    );

    RecoveryComplianceAlertService(RecoveryComplianceAlertRepository repository) {
        this.repository = repository;
    }

    @Transactional
    List<ComplianceAlert> evaluate(long snapshotId, String actor) {
        Map<String, Object> snapshot = repository.snapshot(snapshotId);
        if (snapshot == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Compliance snapshot not found.");
        java.util.ArrayList<ComplianceAlert> generated = new java.util.ArrayList<>();
        for (AlertRule rule : RULES) {
            if (!rule.enabled() || !matches(rule, snapshot)) continue;
            String key = snapshotId + ":" + rule.code();
            if (!repository.activeByKey(key).isEmpty()) continue;
            long id = repository.create(snapshotId, rule, key, actor);
            generated.add(repository.find(id));
        }
        return generated;
    }

    List<ComplianceAlert> list(String status, int limit) {
        if (status != null && !status.isBlank()
                && !List.of("OPEN", "ACKNOWLEDGED", "RESOLVED").contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "status must be OPEN, ACKNOWLEDGED, or RESOLVED.");
        }
        return repository.list(status, Math.max(1, Math.min(limit, 200)));
    }

    ComplianceAlert get(long id) {
        ComplianceAlert alert = repository.find(id);
        if (alert == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Alert not found.");
        return alert;
    }

    ComplianceAlert acknowledge(long id, String actor, String notes) {
        validateNotes(notes);
        return repository.transition(id, "OPEN", "ACKNOWLEDGED",
                actor, notes == null ? "" : notes);
    }

    ComplianceAlert resolve(long id, String actor, String notes) {
        if (notes == null || notes.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Resolution notes are required.");
        }
        validateNotes(notes);
        return repository.transition(id, null, "RESOLVED", actor, notes);
    }

    List<AlertHistoryEvent> history(long id) {
        get(id);
        return repository.historyFor(id);
    }

    List<AlertRule> rules() {
        return RULES;
    }

    private static boolean matches(AlertRule rule, Map<String, Object> snapshot) {
        Object raw = snapshot.get(rule.metric());
        if (!(raw instanceof Number number)) return false;
        int value = number.intValue();
        return "LT".equals(rule.comparator())
                ? value < rule.threshold() : value > rule.threshold();
    }

    private static void validateNotes(String notes) {
        if (notes != null && notes.length() > 1000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Notes must not exceed 1000 characters.");
        }
    }
}

@RestController
@RequestMapping("/api/recovery-compliance-alerts")
class RecoveryComplianceAlertController {
    private final RecoveryComplianceAlertService service;

    RecoveryComplianceAlertController(RecoveryComplianceAlertService service) {
        this.service = service;
    }

    @PostMapping("/evaluate/{snapshotId}")
    List<ComplianceAlert> evaluate(@PathVariable long snapshotId,
            org.springframework.security.core.Authentication auth) {
        return service.evaluate(snapshotId, auth.getName());
    }

    @GetMapping
    List<ComplianceAlert> list(@RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit) {
        return service.list(status, limit);
    }

    @GetMapping("/{alertId}")
    ComplianceAlert get(@PathVariable long alertId) {
        return service.get(alertId);
    }

    @PostMapping("/{alertId}/acknowledge")
    ComplianceAlert acknowledge(@PathVariable long alertId,
            @RequestBody(required = false) AlertActionRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.acknowledge(alertId, auth.getName(),
                request == null ? "" : request.notes());
    }

    @PostMapping("/{alertId}/resolve")
    ComplianceAlert resolve(@PathVariable long alertId,
            @RequestBody AlertActionRequest request,
            org.springframework.security.core.Authentication auth) {
        return service.resolve(alertId, auth.getName(), request.notes());
    }

    @GetMapping("/{alertId}/history")
    List<AlertHistoryEvent> history(@PathVariable long alertId) {
        return service.history(alertId);
    }

    @GetMapping("/rules")
    List<AlertRule> rules() {
        return service.rules();
    }
}

/*
 * PostgreSQL schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_compliance_alerts (
 *   id BIGSERIAL PRIMARY KEY,
 *   snapshot_id BIGINT NOT NULL
 *     REFERENCES sb_recovery_compliance_snapshots(id),
 *   rule_code VARCHAR(60) NOT NULL,
 *   severity VARCHAR(20) NOT NULL
 *     CHECK (severity IN ('INFO','MEDIUM','HIGH','CRITICAL')),
 *   description VARCHAR(500) NOT NULL,
 *   status VARCHAR(20) NOT NULL DEFAULT 'OPEN'
 *     CHECK (status IN ('OPEN','ACKNOWLEDGED','RESOLVED')),
 *   deduplication_key VARCHAR(150) NOT NULL,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   created_by VARCHAR(80) NOT NULL,
 *   acknowledged_by VARCHAR(80),
 *   acknowledged_at TIMESTAMPTZ,
 *   resolved_by VARCHAR(80),
 *   resolved_at TIMESTAMPTZ,
 *   resolution_notes VARCHAR(1000)
 * );
 *
 * CREATE UNIQUE INDEX IF NOT EXISTS uq_recovery_alert_active_key
 *   ON sb_recovery_compliance_alerts(deduplication_key)
 *   WHERE status IN ('OPEN','ACKNOWLEDGED');
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_alert_status_created
 *   ON sb_recovery_compliance_alerts(status,created_at DESC);
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_compliance_alert_history (
 *   id BIGSERIAL PRIMARY KEY,
 *   alert_id BIGINT NOT NULL REFERENCES sb_recovery_compliance_alerts(id),
 *   event_type VARCHAR(30) NOT NULL,
 *   actor VARCHAR(80) NOT NULL,
 *   notes VARCHAR(1000) NOT NULL DEFAULT '',
 *   occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_alert_history
 *   ON sb_recovery_compliance_alert_history(alert_id,occurred_at,id);
 *
 * Example:
 * POST /api/recovery-compliance-alerts/evaluate/42
 * POST /api/recovery-compliance-alerts/7/acknowledge
 *   {"notes":"Investigating the failed verification."}
 * POST /api/recovery-compliance-alerts/7/resolve
 *   {"notes":"Recovery drill rerun completed and evidence reviewed."}
 *
 * Implementation notes:
 * - Rules are fixed in code for this demonstration; the rules endpoint is
 *   informational. A production rules table and admin workflow are advisable.
 * - Alert deduplication is per snapshot and rule. The partial unique index
 *   prevents duplicate active rows for the same key, but concurrent evaluation
 *   may raise a uniqueness exception; callers should retry or handle 409.
 * - Resolved alerts can be generated again for the same snapshot/rule because
 *   only active rows are deduplicated.
 * - This is a single-tenant sample. Add tenant-aware keys and authorization.
 * - Add tests for state transitions, concurrent evaluation, and threshold edges.
 */
