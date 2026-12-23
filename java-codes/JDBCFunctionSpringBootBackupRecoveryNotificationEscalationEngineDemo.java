/*
 * Program 236: Spring Boot PostgreSQL Backup Recovery Notification Escalation Engine
 *
 * Java 17+, Spring Boot 3.x dependencies:
 *   spring-boot-starter-web
 *   spring-boot-starter-jdbc
 *   spring-boot-starter-security
 *   spring-boot-starter-mail
 *   spring-boot-starter-validation
 *   PostgreSQL JDBC driver (runtime)
 *
 * Configuration:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.mail.host=${SMTP_HOST}
 *   spring.mail.port=${SMTP_PORT:587}
 *   spring.mail.username=${SMTP_USERNAME}
 *   spring.mail.password=${SMTP_PASSWORD}
 *   spring.mail.properties.mail.smtp.auth=true
 *   spring.mail.properties.mail.smtp.starttls.enable=true
 *   app.notifications.from=${MAIL_FROM}
 *   app.escalation.enabled=true
 *   app.escalation.fixed-delay-ms=60000
 *   app.escalation.batch-size=50
 *
 * Purpose:
 *   Escalate OPEN / ACKNOWLEDGED critical or high-severity backup compliance
 *   alerts that have remained unacknowledged beyond configured thresholds.
 *   Each escalation step selects a configured operator recipient, persists
 *   an escalation event, and records email delivery outcome.
 *
 * APIs (HTTP Basic authentication):
 *   GET  /api/recovery-escalations/policies
 *   PUT  /api/recovery-escalations/policies
 *   POST /api/recovery-escalations/evaluate
 *   GET  /api/recovery-escalations/events?limit=50
 *   GET  /api/recovery-escalations/events/{id}
 *
 * Existing table expected:
 *   sb_users(username,password_hash)
 *   sb_recovery_compliance_alerts(id,severity,description,status,created_at)
 *
 * New policy, recipient and event tables are defined at the bottom.
 *
 * Safety/operations:
 *   - Escalation is notification-only: it does not acknowledge, resolve,
 *     close, or otherwise mutate the original compliance alert.
 *   - A unique key prevents duplicate escalation events for the same alert
 *     and escalation level.
 *   - PostgreSQL row locks coordinate multiple application instances.
 *   - Email and database writes cannot be made exactly-once atomically.
 *     Provider idempotency/outbox processing is recommended for production.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(RecoveryEscalationProperties.class)
public class JDBCFunctionSpringBootBackupRecoveryNotificationEscalationEngineDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryNotificationEscalationEngineDemo.class,
                args);
    }
}

@ConfigurationProperties(prefix = "app.escalation")
record RecoveryEscalationProperties(boolean enabled, long fixedDelayMs,
                                    int batchSize) {}

@Configuration
class RecoveryEscalationSecurityConfiguration {
    @Bean
    UserDetailsService recoveryEscalationUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("RECOVERY_ESCALATION_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain recoveryEscalationSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-escalations/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record EscalationPolicy(long id, String severity, int level,
                        int delayMinutes, boolean enabled) {}

record EscalationPolicyRequest(
        @NotBlank @Size(max = 20) String severity,
        @Min(1) @Max(5) int level,
        @Min(1) @Max(10080) int delayMinutes,
        boolean enabled) {}

record EscalationRecipient(long id, String severity, int level,
                           String emailAddress, boolean enabled) {}

record EscalationRecipientRequest(
        @NotBlank @Size(max = 20) String severity,
        @Min(1) @Max(5) int level,
        @NotBlank @Email @Size(max = 254) String emailAddress,
        boolean enabled) {}

record EscalationEvent(long id, long alertId, String severity,
                       int escalationLevel, String recipient,
                       String status, String errorSummary,
                       Instant createdAt, Instant sentAt) {}

record EscalationEvaluationResult(int examined, int created,
                                  int sent, int failed, int skipped) {}

record PendingEscalation(long alertId, String severity,
                          String description, Instant alertCreatedAt,
                          int level, int delayMinutes, String recipient) {}

@Repository
class RecoveryEscalationRepository {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    RecoveryEscalationRepository(JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    List<EscalationPolicy> policies() {
        return jdbc.query("""
                SELECT id,severity,escalation_level,delay_minutes,enabled
                FROM sb_recovery_escalation_policies
                ORDER BY severity,escalation_level
                """, (rs, row) -> new EscalationPolicy(rs.getLong("id"),
                rs.getString("severity"), rs.getInt("escalation_level"),
                rs.getInt("delay_minutes"), rs.getBoolean("enabled")));
    }

    void savePolicy(EscalationPolicyRequest request) {
        jdbc.update("""
                INSERT INTO sb_recovery_escalation_policies
                  (severity,escalation_level,delay_minutes,enabled,updated_at)
                VALUES (?,?,?,?,CURRENT_TIMESTAMP)
                ON CONFLICT (severity,escalation_level) DO UPDATE SET
                  delay_minutes=EXCLUDED.delay_minutes,
                  enabled=EXCLUDED.enabled,updated_at=CURRENT_TIMESTAMP
                """, request.severity(), request.level(),
                request.delayMinutes(), request.enabled());
    }

    void saveRecipient(EscalationRecipientRequest request) {
        jdbc.update("""
                INSERT INTO sb_recovery_escalation_recipients
                  (severity,escalation_level,email_address,enabled,updated_at)
                VALUES (?,?,?,?,CURRENT_TIMESTAMP)
                ON CONFLICT (severity,escalation_level,email_address) DO UPDATE SET
                  enabled=EXCLUDED.enabled,updated_at=CURRENT_TIMESTAMP
                """, request.severity(), request.level(),
                request.emailAddress(), request.enabled());
    }

    List<EscalationRecipient> recipients() {
        return jdbc.query("""
                SELECT id,severity,escalation_level,email_address,enabled
                FROM sb_recovery_escalation_recipients
                ORDER BY severity,escalation_level,email_address
                """, (rs, row) -> new EscalationRecipient(rs.getLong("id"),
                rs.getString("severity"), rs.getInt("escalation_level"),
                rs.getString("email_address"), rs.getBoolean("enabled")));
    }

    List<PendingEscalation> claimCandidates(int limit) {
        return transaction.execute(status -> jdbc.query("""
                SELECT a.id AS alert_id,a.severity,a.description,a.created_at,
                       p.escalation_level,p.delay_minutes,r.email_address
                FROM sb_recovery_compliance_alerts a
                JOIN sb_recovery_escalation_policies p
                  ON p.severity=a.severity AND p.enabled=TRUE
                JOIN sb_recovery_escalation_recipients r
                  ON r.severity=p.severity
                 AND r.escalation_level=p.escalation_level
                 AND r.enabled=TRUE
                WHERE a.status='OPEN'
                  AND a.created_at <= CURRENT_TIMESTAMP
                       - (p.delay_minutes * INTERVAL '1 minute')
                  AND NOT EXISTS (
                    SELECT 1 FROM sb_recovery_escalation_events e
                    WHERE e.alert_id=a.id
                      AND e.escalation_level=p.escalation_level
                  )
                ORDER BY a.created_at,p.escalation_level
                FOR UPDATE OF a SKIP LOCKED
                LIMIT ?
                """, (rs, row) -> mapPending(rs), limit));
    }

    Long createEvent(PendingEscalation candidate) {
        List<Long> ids = jdbc.query("""
                INSERT INTO sb_recovery_escalation_events
                  (alert_id,severity,escalation_level,recipient,status,created_at)
                VALUES (?,?,?,?,'PENDING',CURRENT_TIMESTAMP)
                ON CONFLICT (alert_id,escalation_level) DO NOTHING
                RETURNING id
                """, (rs, row) -> rs.getLong(1), candidate.alertId(),
                candidate.severity(), candidate.level(), candidate.recipient());
        return ids.isEmpty() ? null : ids.get(0);
    }

    void markSent(long id) {
        jdbc.update("""
                UPDATE sb_recovery_escalation_events
                SET status='SENT',sent_at=CURRENT_TIMESTAMP,error_summary=NULL
                WHERE id=? AND status='PENDING'
                """, id);
    }

    void markFailed(long id, String error) {
        jdbc.update("""
                UPDATE sb_recovery_escalation_events
                SET status='FAILED',error_summary=?
                WHERE id=? AND status='PENDING'
                """, safeError(error), id);
    }

    List<EscalationEvent> events(int limit) {
        return jdbc.query("""
                SELECT id,alert_id,severity,escalation_level,recipient,status,
                       error_summary,created_at,sent_at
                FROM sb_recovery_escalation_events
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapEvent(rs), limit);
    }

    EscalationEvent event(long id) {
        List<EscalationEvent> rows = jdbc.query("""
                SELECT id,alert_id,severity,escalation_level,recipient,status,
                       error_summary,created_at,sent_at
                FROM sb_recovery_escalation_events WHERE id=?
                """, (rs, row) -> mapEvent(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static PendingEscalation mapPending(ResultSet rs) throws SQLException {
        return new PendingEscalation(rs.getLong("alert_id"), rs.getString("severity"),
                rs.getString("description"), rs.getTimestamp("created_at").toInstant(),
                rs.getInt("escalation_level"), rs.getInt("delay_minutes"),
                rs.getString("email_address"));
    }

    private static EscalationEvent mapEvent(ResultSet rs) throws SQLException {
        Timestamp sent = rs.getTimestamp("sent_at");
        return new EscalationEvent(rs.getLong("id"), rs.getLong("alert_id"),
                rs.getString("severity"), rs.getInt("escalation_level"),
                rs.getString("recipient"), rs.getString("status"),
                rs.getString("error_summary"),
                rs.getTimestamp("created_at").toInstant(),
                sent == null ? null : sent.toInstant());
    }

    private static String safeError(String error) {
        if (error == null) return "Unspecified notification error.";
        String safe = error.replaceAll("[\\r\\n\\t]", " ")
                .replaceAll("(?i)(password|token|secret)=\\S+", "$1=[REDACTED]");
        return safe.substring(0, Math.min(500, safe.length()));
    }
}

@Service
class RecoveryEscalationService {
    private final RecoveryEscalationRepository repository;
    private final JavaMailSender mailSender;
    private final RecoveryEscalationProperties properties;
    private final String fromAddress;

    RecoveryEscalationService(RecoveryEscalationRepository repository,
            JavaMailSender mailSender, RecoveryEscalationProperties properties,
            org.springframework.core.env.Environment environment) {
        this.repository = repository;
        this.mailSender = mailSender;
        this.properties = properties;
        this.fromAddress = environment.getProperty("app.notifications.from", "");
    }

    @Scheduled(fixedDelayString = "${app.escalation.fixed-delay-ms:60000}")
    public void scheduledEvaluation() {
        if (properties.enabled()) evaluate();
    }

    EscalationEvaluationResult evaluate() {
        List<PendingEscalation> candidates = repository.claimCandidates(
                Math.max(1, Math.min(properties.batchSize(), 200)));
        int created = 0, sent = 0, failed = 0, skipped = 0;
        for (PendingEscalation candidate : candidates) {
            Long eventId = repository.createEvent(candidate);
            if (eventId == null) {
                skipped++;
                continue;
            }
            created++;
            try {
                if (fromAddress.isBlank()) {
                    throw new IllegalStateException(
                            "app.notifications.from is not configured.");
                }
                SimpleMailMessage message = new SimpleMailMessage();
                message.setFrom(fromAddress);
                message.setTo(candidate.recipient());
                message.setSubject("[Backup Recovery Escalation] "
                        + candidate.severity() + " alert #" + candidate.alertId()
                        + " - Level " + candidate.level());
                message.setText("A backup recovery compliance alert remains open.\n\n"
                        + "Alert ID: " + candidate.alertId() + "\n"
                        + "Severity: " + candidate.severity() + "\n"
                        + "Escalation level: " + candidate.level() + "\n"
                        + "Alert description: " + candidate.description() + "\n"
                        + "Created: " + candidate.alertCreatedAt() + "\n");
                mailSender.send(message);
                repository.markSent(eventId);
                sent++;
            } catch (Exception e) {
                repository.markFailed(eventId, e.getMessage());
                failed++;
            }
        }
        return new EscalationEvaluationResult(candidates.size(), created,
                sent, failed, skipped);
    }

    List<EscalationPolicy> policies() {
        return repository.policies();
    }

    void savePolicy(EscalationPolicyRequest request) {
        String severity = request.severity().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("CRITICAL", "HIGH", "MEDIUM", "LOW").contains(severity)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported severity.");
        }
        repository.savePolicy(new EscalationPolicyRequest(severity, request.level(),
                request.delayMinutes(), request.enabled()));
    }

    void saveRecipient(EscalationRecipientRequest request) {
        String severity = request.severity().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("CRITICAL", "HIGH", "MEDIUM", "LOW").contains(severity)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported severity.");
        }
        repository.saveRecipient(new EscalationRecipientRequest(severity,
                request.level(), request.emailAddress(), request.enabled()));
    }

    List<EscalationRecipient> recipients() {
        return repository.recipients();
    }

    List<EscalationEvent> events(int limit) {
        return repository.events(Math.max(1, Math.min(limit, 200)));
    }

    EscalationEvent event(long id) {
        EscalationEvent event = repository.event(id);
        if (event == null) throw new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Escalation event not found.");
        return event;
    }
}

@RestController
@RequestMapping("/api/recovery-escalations")
class RecoveryEscalationController {
    private final RecoveryEscalationService service;

    RecoveryEscalationController(RecoveryEscalationService service) {
        this.service = service;
    }

    @GetMapping("/policies")
    List<EscalationPolicy> policies() {
        return service.policies();
    }

    @PutMapping("/policies")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void savePolicy(@Valid @RequestBody EscalationPolicyRequest request) {
        service.savePolicy(request);
    }

    @GetMapping("/recipients")
    List<EscalationRecipient> recipients() {
        return service.recipients();
    }

    @PutMapping("/recipients")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void saveRecipient(@Valid @RequestBody EscalationRecipientRequest request) {
        service.saveRecipient(request);
    }

    @PostMapping("/evaluate")
    EscalationEvaluationResult evaluate() {
        return service.evaluate();
    }

    @GetMapping("/events")
    List<EscalationEvent> events(@RequestParam(defaultValue = "50") int limit) {
        return service.events(limit);
    }

    @GetMapping("/events/{id}")
    EscalationEvent event(@PathVariable long id) {
        return service.event(id);
    }
}

/*
 * PostgreSQL schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_escalation_policies (
 *   id BIGSERIAL PRIMARY KEY,
 *   severity VARCHAR(20) NOT NULL
 *     CHECK (severity IN ('CRITICAL','HIGH','MEDIUM','LOW')),
 *   escalation_level INTEGER NOT NULL CHECK (escalation_level BETWEEN 1 AND 5),
 *   delay_minutes INTEGER NOT NULL CHECK (delay_minutes BETWEEN 1 AND 10080),
 *   enabled BOOLEAN NOT NULL DEFAULT TRUE,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   UNIQUE(severity,escalation_level)
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_escalation_recipients (
 *   id BIGSERIAL PRIMARY KEY,
 *   severity VARCHAR(20) NOT NULL
 *     CHECK (severity IN ('CRITICAL','HIGH','MEDIUM','LOW')),
 *   escalation_level INTEGER NOT NULL CHECK (escalation_level BETWEEN 1 AND 5),
 *   email_address VARCHAR(254) NOT NULL,
 *   enabled BOOLEAN NOT NULL DEFAULT TRUE,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   UNIQUE(severity,escalation_level,email_address),
 *   FOREIGN KEY (severity,escalation_level)
 *     REFERENCES sb_recovery_escalation_policies(severity,escalation_level)
 * );
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_escalation_events (
 *   id BIGSERIAL PRIMARY KEY,
 *   alert_id BIGINT NOT NULL REFERENCES sb_recovery_compliance_alerts(id),
 *   severity VARCHAR(20) NOT NULL,
 *   escalation_level INTEGER NOT NULL CHECK (escalation_level BETWEEN 1 AND 5),
 *   recipient VARCHAR(254) NOT NULL,
 *   status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING','SENT','FAILED')),
 *   error_summary VARCHAR(500),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   sent_at TIMESTAMPTZ,
 *   UNIQUE(alert_id,escalation_level)
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_recovery_escalation_events_created
 *   ON sb_recovery_escalation_events(created_at DESC);
 *
 * Seed example:
 * INSERT INTO sb_recovery_escalation_policies(severity,escalation_level,delay_minutes)
 * VALUES ('CRITICAL',1,5),('CRITICAL',2,15),('HIGH',1,30)
 * ON CONFLICT (severity,escalation_level) DO NOTHING;
 *
 * Insert matching enabled recipient rows only after creating the policies.
 *
 * Production notes:
 * - This example evaluates only alerts whose status is OPEN. If ACKNOWLEDGED
 *   alerts must also escalate, define the acknowledgement semantics explicitly.
 * - A failed event is not automatically resent because the unique key prevents
 *   another event at that level. Add an explicit retry state/endpoint or outbox
 *   worker before relying on automatic retry.
 * - The current recipient lookup may produce multiple recipients for one level;
 *   each candidate is independently protected by the unique alert/level key,
 *   so configure one recipient per severity/level in this simple sample.
 * - For reliable multi-recipient fan-out, make uniqueness include recipient.
 * - The alert row lock is held only during candidate selection transaction;
 *   a durable claim/outbox state is recommended for stronger coordination.
 * - Restrict policy and recipient administration to a dedicated role in
 *   production. This sample authenticates users but does not implement
 *   fine-grained authorization.
 * - Validate the alert table's actual column names against Program 232 schema.
 */
