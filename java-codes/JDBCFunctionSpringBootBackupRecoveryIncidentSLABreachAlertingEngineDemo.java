/*
 * Program 239: Spring Boot PostgreSQL Backup Recovery Incident SLA Breach Alerting Engine
 *
 * Java 17+, Spring Boot 3.x:
 *   spring-boot-starter-web, spring-boot-starter-jdbc,
 *   spring-boot-starter-security, spring-boot-starter-validation,
 *   spring-boot-starter-mail, PostgreSQL JDBC driver.
 *
 * Configuration:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.mail.host=${SMTP_HOST}
 *   spring.mail.port=${SMTP_PORT:587}
 *   spring.mail.username=${SMTP_USER}
 *   spring.mail.password=${SMTP_PASSWORD}
 *   spring.mail.properties.mail.smtp.auth=true
 *   spring.mail.properties.mail.smtp.starttls.enable=true
 *   app.incident-sla-alerts.enabled=true
 *   app.incident-sla-alerts.fixed-delay-ms=60000
 *   app.incident-sla-alerts.batch-size=200
 *   app.incident-sla-alerts.from-address=backup-alerts@example.com
 *
 * APIs (HTTP Basic authentication):
 *   GET  /api/recovery-incident-sla-alerts/config
 *   PUT  /api/recovery-incident-sla-alerts/config
 *   POST /api/recovery-incident-sla-alerts/evaluate
 *   GET  /api/recovery-incident-sla-alerts/events?status=PENDING&limit=100
 *   GET  /api/recovery-incident-sla-alerts/events/{id}
 *   POST /api/recovery-incident-sla-alerts/events/{id}/retry
 *
 * Existing tables:
 *   sb_users(username,password_hash)
 *   sb_recovery_incidents(id,priority,status,created_at,first_response_at,
 *                         resolved_at,owner_username)
 *   sb_recovery_incident_sla_policies(priority,response_target_minutes,
 *                                      resolution_target_minutes,enabled)
 *
 * This program creates durable alert events for breached SLA objectives and
 * dispatches email notifications. It does not change incident status.
 *
 * Delivery semantics:
 *   - A unique key per incident, objective and breach occurrence prevents
 *     duplicate event creation for the same breach.
 *   - Delivery is at-least-once: an SMTP timeout after server acceptance can
 *     result in a duplicate email on retry.
 *   - Failed deliveries remain visible and can be retried.
 *   - SMTP is the only implemented channel. The schema keeps channel explicit
 *     so a future webhook/chat adapter can be added.
 *   - This is an operational sample; add rate limiting, recipient allow-lists,
 *     secret management and integration tests before production.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(SlaAlertProperties.class)
public class JDBCFunctionSpringBootBackupRecoveryIncidentSLABreachAlertingEngineDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryIncidentSLABreachAlertingEngineDemo.class,
                args);
    }
}

@ConfigurationProperties(prefix = "app.incident-sla-alerts")
record SlaAlertProperties(boolean enabled, long fixedDelayMs, int batchSize,
                          String fromAddress) {}

@Configuration
class SlaAlertSecurityConfiguration {
    @Bean
    UserDetailsService slaAlertUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("SLA_ALERT_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain slaAlertSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/recovery-incident-sla-alerts/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record SlaAlertConfig(boolean enabled, String fallbackEmail,
                      int retryLimit, int retryDelayMinutes) {}

record SlaAlertConfigRequest(boolean enabled,
        @Email @Size(max = 254) String fallbackEmail,
        @Min(1) int retryLimit, @Min(1) int retryDelayMinutes) {}

record SlaAlertEvent(long id, long incidentId, String objective,
        String severity, String recipient, String channel, String status,
        int attemptCount, Instant breachDetectedAt, Instant nextAttemptAt,
        Instant sentAt, String lastError, String deduplicationKey) {}

record SlaBreachCandidate(long incidentId, String priority, String objective,
        String ownerUsername, Instant deadline, Instant detectedAt) {}

record SlaAlertEvaluation(int incidentsChecked, int breachEventsCreated,
                          int notificationsDispatched, int dispatchFailures,
                          Instant evaluatedAt) {}

@Repository
class SlaAlertRepository {
    private final JdbcTemplate jdbc;

    SlaAlertRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    SlaAlertConfig config() {
        List<SlaAlertConfig> rows = jdbc.query("""
                SELECT enabled,fallback_email,retry_limit,retry_delay_minutes
                FROM sb_recovery_incident_sla_alert_config WHERE id=1
                """, (rs, row) -> new SlaAlertConfig(rs.getBoolean("enabled"),
                rs.getString("fallback_email"), rs.getInt("retry_limit"),
                rs.getInt("retry_delay_minutes")));
        return rows.isEmpty() ? new SlaAlertConfig(false, null, 3, 10) : rows.get(0);
    }

    void saveConfig(SlaAlertConfigRequest request) {
        jdbc.update("""
                INSERT INTO sb_recovery_incident_sla_alert_config
                  (id,enabled,fallback_email,retry_limit,retry_delay_minutes,updated_at)
                VALUES (1,?,?,?,?,CURRENT_TIMESTAMP)
                ON CONFLICT (id) DO UPDATE SET
                  enabled=EXCLUDED.enabled,
                  fallback_email=EXCLUDED.fallback_email,
                  retry_limit=EXCLUDED.retry_limit,
                  retry_delay_minutes=EXCLUDED.retry_delay_minutes,
                  updated_at=CURRENT_TIMESTAMP
                """, request.enabled(), blankToNull(request.fallbackEmail()),
                request.retryLimit(), request.retryDelayMinutes());
    }

    List<SlaBreachCandidate> breachedCandidates() {
        return jdbc.query("""
                SELECT i.id,i.priority,i.owner_username,
                       'RESPONSE' AS objective,
                       i.created_at + (p.response_target_minutes * INTERVAL '1 minute')
                         AS deadline
                FROM sb_recovery_incidents i
                JOIN sb_recovery_incident_sla_policies p
                  ON p.priority=i.priority AND p.enabled=TRUE
                WHERE i.first_response_at IS NULL
                  AND i.status NOT IN ('RESOLVED','CLOSED')
                  AND CURRENT_TIMESTAMP >
                      i.created_at + (p.response_target_minutes * INTERVAL '1 minute')
                UNION ALL
                SELECT i.id,i.priority,i.owner_username,
                       'RESOLUTION' AS objective,
                       i.created_at + (p.resolution_target_minutes * INTERVAL '1 minute')
                         AS deadline
                FROM sb_recovery_incidents i
                JOIN sb_recovery_incident_sla_policies p
                  ON p.priority=i.priority AND p.enabled=TRUE
                WHERE i.resolved_at IS NULL
                  AND i.status NOT IN ('RESOLVED','CLOSED')
                  AND CURRENT_TIMESTAMP >
                      i.created_at + (p.resolution_target_minutes * INTERVAL '1 minute')
                ORDER BY deadline
                """, (rs, row) -> new SlaBreachCandidate(
                rs.getLong("id"), rs.getString("priority"),
                rs.getString("objective"), rs.getString("owner_username"),
                rs.getTimestamp("deadline").toInstant(), Instant.now()));
    }

    int createEvent(SlaBreachCandidate candidate, String recipient, String key) {
        return jdbc.update("""
                INSERT INTO sb_recovery_incident_sla_alert_events
                  (incident_id,objective,severity,recipient,channel,status,
                   attempt_count,breach_detected_at,next_attempt_at,
                   deduplication_key,created_at,updated_at)
                VALUES (?,?,?,?,'EMAIL','PENDING',0,CURRENT_TIMESTAMP,
                        CURRENT_TIMESTAMP,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                ON CONFLICT (deduplication_key) DO NOTHING
                """, candidate.incidentId(), candidate.objective(),
                candidate.priority(), recipient, key);
    }

    List<SlaAlertEvent> dueEvents(int limit) {
        return jdbc.query("""
                SELECT id,incident_id,objective,severity,recipient,channel,status,
                       attempt_count,breach_detected_at,next_attempt_at,sent_at,
                       last_error,deduplication_key
                FROM sb_recovery_incident_sla_alert_events
                WHERE status IN ('PENDING','RETRY')
                  AND next_attempt_at <= CURRENT_TIMESTAMP
                ORDER BY next_attempt_at,id
                LIMIT ?
                """, (rs, row) -> mapEvent(rs), limit);
    }

    SlaAlertEvent event(long id) {
        List<SlaAlertEvent> rows = jdbc.query("""
                SELECT id,incident_id,objective,severity,recipient,channel,status,
                       attempt_count,breach_detected_at,next_attempt_at,sent_at,
                       last_error,deduplication_key
                FROM sb_recovery_incident_sla_alert_events WHERE id=?
                """, (rs, row) -> mapEvent(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    void markSent(long id) {
        jdbc.update("""
                UPDATE sb_recovery_incident_sla_alert_events
                SET status='SENT',attempt_count=attempt_count+1,
                    sent_at=CURRENT_TIMESTAMP,last_error=NULL,
                    updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status IN ('PENDING','RETRY')
                """, id);
    }

    void markFailure(long id, int retryLimit, int delayMinutes, String error) {
        jdbc.update("""
                UPDATE sb_recovery_incident_sla_alert_events
                SET attempt_count=attempt_count+1,
                    status=CASE WHEN attempt_count+1 >= ? THEN 'FAILED' ELSE 'RETRY' END,
                    next_attempt_at=CURRENT_TIMESTAMP + (? * INTERVAL '1 minute'),
                    last_error=?,updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status IN ('PENDING','RETRY')
                """, retryLimit, delayMinutes, safe(error), id);
    }

    int retry(long id) {
        return jdbc.update("""
                UPDATE sb_recovery_incident_sla_alert_events
                SET status='RETRY',next_attempt_at=CURRENT_TIMESTAMP,
                    last_error=NULL,updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='FAILED'
                """, id);
    }

    List<SlaAlertEvent> events(String status, int limit) {
        if (status == null || status.isBlank()) {
            return jdbc.query("""
                    SELECT id,incident_id,objective,severity,recipient,channel,status,
                           attempt_count,breach_detected_at,next_attempt_at,sent_at,
                           last_error,deduplication_key
                    FROM sb_recovery_incident_sla_alert_events
                    ORDER BY created_at DESC,id DESC LIMIT ?
                    """, (rs, row) -> mapEvent(rs), limit);
        }
        return jdbc.query("""
                SELECT id,incident_id,objective,severity,recipient,channel,status,
                       attempt_count,breach_detected_at,next_attempt_at,sent_at,
                       last_error,deduplication_key
                FROM sb_recovery_incident_sla_alert_events
                WHERE status=? ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> mapEvent(rs), status, limit);
    }

    private static SlaAlertEvent mapEvent(ResultSet rs) throws SQLException {
        return new SlaAlertEvent(rs.getLong("id"), rs.getLong("incident_id"),
                rs.getString("objective"), rs.getString("severity"),
                rs.getString("recipient"), rs.getString("channel"),
                rs.getString("status"), rs.getInt("attempt_count"),
                rs.getTimestamp("breach_detected_at").toInstant(),
                instant(rs.getTimestamp("next_attempt_at")),
                instant(rs.getTimestamp("sent_at")), rs.getString("last_error"),
                rs.getString("deduplication_key"));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String safe(String value) {
        if (value == null) return "Unspecified delivery error";
        String cleaned = value.replaceAll("[\\r\\n\\t]", " ");
        return cleaned.substring(0, Math.min(500, cleaned.length()));
    }
}

@Service
class SlaAlertService {
    private static final Set<String> EVENT_STATUSES =
            Set.of("PENDING", "RETRY", "SENT", "FAILED");
    private final SlaAlertRepository repository;
    private final JavaMailSender mailSender;
    private final SlaAlertProperties properties;

    SlaAlertService(SlaAlertRepository repository, JavaMailSender mailSender,
                    SlaAlertProperties properties) {
        this.repository = repository;
        this.mailSender = mailSender;
        this.properties = properties;
    }

    SlaAlertConfig config() {
        return repository.config();
    }

    void saveConfig(SlaAlertConfigRequest request) {
        if (request.retryLimit() > 20 || request.retryDelayMinutes() > 1440) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Retry limit or delay exceeds the permitted maximum.");
        }
        repository.saveConfig(request);
    }

    @Scheduled(fixedDelayString = "${app.incident-sla-alerts.fixed-delay-ms:60000}")
    public void scheduledRun() {
        if (properties.enabled()) evaluateAndDispatch();
    }

    @Transactional
    SlaAlertEvaluation evaluateAndDispatch() {
        Instant evaluatedAt = Instant.now();
        SlaAlertConfig config = repository.config();
        if (!config.enabled()) {
            return new SlaAlertEvaluation(0, 0, 0, 0, evaluatedAt);
        }
        List<SlaBreachCandidate> candidates = repository.breachedCandidates();
        int created = 0;
        for (SlaBreachCandidate candidate : candidates) {
            String recipient = recipient(candidate.ownerUsername(), config.fallbackEmail());
            if (recipient == null) continue;
            String key = candidate.incidentId() + ":" + candidate.objective()
                    + ":" + candidate.deadline().toEpochMilli();
            created += repository.createEvent(candidate, recipient, key);
        }
        int sent = 0;
        int failed = 0;
        for (SlaAlertEvent event : repository.dueEvents(
                Math.max(1, Math.min(properties.batchSize(), 1000)))) {
            try {
                send(event);
                repository.markSent(event.id());
                sent++;
            } catch (Exception ex) {
                repository.markFailure(event.id(), config.retryLimit(),
                        config.retryDelayMinutes(), ex.getMessage());
                failed++;
            }
        }
        return new SlaAlertEvaluation(candidates.size(), created, sent, failed, evaluatedAt);
    }

    List<SlaAlertEvent> events(String status, int limit) {
        String normalized = status == null || status.isBlank()
                ? null : status.trim().toUpperCase(Locale.ROOT);
        if (normalized != null && !EVENT_STATUSES.contains(normalized)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported event status.");
        }
        return repository.events(normalized, bounded(limit, 500));
    }

    SlaAlertEvent event(long id) {
        SlaAlertEvent event = repository.event(id);
        if (event == null) throw notFound();
        return event;
    }

    void retry(long id) {
        SlaAlertEvent event = event(id);
        if (!"FAILED".equals(event.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only failed events can be manually retried.");
        }
        if (repository.retry(id) != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Event state changed; reload and retry.");
        }
    }

    private void send(SlaAlertEvent event) {
        if (!"EMAIL".equals(event.channel())) {
            throw new IllegalStateException("Unsupported notification channel.");
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(properties.fromAddress());
        message.setTo(event.recipient());
        message.setSubject("[Backup SLA " + event.severity() + "] "
                + event.objective() + " breach for incident #" + event.incidentId());
        message.setText("""
                A backup recovery incident has breached its %s SLA.

                Incident ID: %d
                Priority: %s
                Breach detected: %s

                Review the incident in the recovery incident management system.
                """.formatted(event.objective(), event.incidentId(),
                event.severity(), event.breachDetectedAt()));
        mailSender.send(message);
    }

    private static String recipient(String owner, String fallback) {
        // Usernames are not email addresses; owner routing needs a verified
        // user-to-email directory. This demo deliberately uses fallback email
        // rather than guessing an address from the username.
        return fallback == null || fallback.isBlank() ? null : fallback;
    }

    private static int bounded(int value, int max) {
        return Math.max(1, Math.min(value, max));
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Alert event not found.");
    }
}

@RestController
@RequestMapping("/api/recovery-incident-sla-alerts")
class SlaAlertController {
    private final SlaAlertService service;

    SlaAlertController(SlaAlertService service) {
        this.service = service;
    }

    @GetMapping("/config")
    SlaAlertConfig config() {
        return service.config();
    }

    @PutMapping("/config")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void config(@Valid @RequestBody SlaAlertConfigRequest request) {
        service.saveConfig(request);
    }

    @PostMapping("/evaluate")
    SlaAlertEvaluation evaluate() {
        return service.evaluateAndDispatch();
    }

    @GetMapping("/events")
    List<SlaAlertEvent> events(@RequestParam(required = false) String status,
            @RequestParam(defaultValue = "100") int limit) {
        return service.events(status, limit);
    }

    @GetMapping("/events/{id}")
    SlaAlertEvent event(@PathVariable long id) {
        return service.event(id);
    }

    @PostMapping("/events/{id}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void retry(@PathVariable long id) {
        service.retry(id);
    }
}

/*
 * PostgreSQL schema:
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_incident_sla_alert_config (
 *   id INTEGER PRIMARY KEY CHECK (id=1),
 *   enabled BOOLEAN NOT NULL DEFAULT FALSE,
 *   fallback_email VARCHAR(254),
 *   retry_limit INTEGER NOT NULL DEFAULT 3 CHECK (retry_limit BETWEEN 1 AND 20),
 *   retry_delay_minutes INTEGER NOT NULL DEFAULT 10
 *     CHECK (retry_delay_minutes BETWEEN 1 AND 1440),
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * INSERT INTO sb_recovery_incident_sla_alert_config
 *   (id,enabled,retry_limit,retry_delay_minutes)
 * VALUES (1,FALSE,3,10) ON CONFLICT (id) DO NOTHING;
 *
 * CREATE TABLE IF NOT EXISTS sb_recovery_incident_sla_alert_events (
 *   id BIGSERIAL PRIMARY KEY,
 *   incident_id BIGINT NOT NULL REFERENCES sb_recovery_incidents(id),
 *   objective VARCHAR(20) NOT NULL CHECK (objective IN ('RESPONSE','RESOLUTION')),
 *   severity VARCHAR(20) NOT NULL,
 *   recipient VARCHAR(254) NOT NULL,
 *   channel VARCHAR(20) NOT NULL CHECK (channel IN ('EMAIL')),
 *   status VARCHAR(20) NOT NULL
 *     CHECK (status IN ('PENDING','RETRY','SENT','FAILED')),
 *   attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
 *   breach_detected_at TIMESTAMPTZ NOT NULL,
 *   next_attempt_at TIMESTAMPTZ,
 *   sent_at TIMESTAMPTZ,
 *   last_error VARCHAR(500),
 *   deduplication_key VARCHAR(160) NOT NULL UNIQUE,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_sla_alert_events_due
 *   ON sb_recovery_incident_sla_alert_events(status,next_attempt_at,id);
 *
 * CREATE INDEX IF NOT EXISTS idx_sla_alert_events_incident
 *   ON sb_recovery_incident_sla_alert_events(incident_id,created_at DESC);
 *
 * Setup:
 * 1. Apply Program 237 and 238 schemas, including first_response_at.
 * 2. Create the two tables above and insert the singleton config row.
 * 3. Configure SMTP credentials through environment variables or a secret
 *    manager. Never commit SMTP credentials to source control.
 * 4. Configure a verified fallback_email before enabling alerts.
 * 5. Enable app.incident-sla-alerts.enabled only after a test delivery.
 *
 * Limitations to address before production:
 * - Owner usernames are not mapped to email addresses; only fallback routing
 *   is used. Integrate a verified user directory for per-owner notifications.
 * - A multi-instance deployment can select the same due event concurrently.
 *   Add row claiming with SELECT ... FOR UPDATE SKIP LOCKED or a lease token.
 * - SMTP delivery is at-least-once, not exactly-once.
 * - No webhook/chat channel, quiet hours, escalation tiers, or digest mode.
 * - The current retry endpoint schedules a retry but the scheduled worker
 *   performs the actual send.
 * - Apply role-based authorization and rate limits to manual evaluation/retry.
 */
