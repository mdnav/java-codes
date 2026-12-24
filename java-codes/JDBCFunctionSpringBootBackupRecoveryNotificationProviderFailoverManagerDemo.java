/*
 * Program 245: Spring Boot SMTP Provider Failover Manager
 *
 * Java 17+, Spring Boot 3.x:
 *   spring-boot-starter-web, spring-boot-starter-jdbc,
 *   spring-boot-starter-security, spring-boot-starter-validation,
 *   spring-boot-starter-mail, PostgreSQL JDBC driver.
 *
 * Required configuration (use a secret manager for credentials):
 *   app.mail-failover.primary.host=...
 *   app.mail-failover.primary.port=587
 *   app.mail-failover.primary.username=...
 *   app.mail-failover.primary.password=...
 *   app.mail-failover.primary.from=alerts@example.com
 *   app.mail-failover.secondary.host=...
 *   app.mail-failover.secondary.port=587
 *   app.mail-failover.secondary.username=...
 *   app.mail-failover.secondary.password=...
 *   app.mail-failover.secondary.from=alerts@example.com
 *   app.mail-failover.connect-timeout-ms=3000
 *
 * APIs (HTTP Basic authenticated):
 *   GET  /api/mail-failover/providers
 *   GET  /api/mail-failover/history?limit=100
 *   POST /api/mail-failover/send
 *
 * Migration SQL is included below. This is an operational example; protect
 * the send endpoint with a dedicated role and strict network controls.
 *
 * Failover semantics:
 *   1. Probe primary TCP reachability before sending.
 *   2. If primary is unreachable, probe and use secondary.
 *   3. If primary is reachable, attempt primary exactly once.
 *   4. If the SMTP send call throws, record an ambiguous/failed result and DO
 *      NOT automatically send through secondary: the provider may have accepted
 *      the message before the connection failed.
 *   5. If secondary is selected before sending, no primary send is attempted.
 *
 * A TCP probe is not an SMTP transaction or delivery guarantee. Provider
 * selection is not equivalent to inbox delivery. Correlate with Programs 241
 * and 243 for actual dispatch and attempt records.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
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
import org.springframework.mail.javamail.JavaMailSenderImpl;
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

import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;

@SpringBootApplication
@EnableConfigurationProperties(MailFailoverProperties.class)
public class JDBCFunctionSpringBootBackupRecoveryNotificationProviderFailoverManagerDemo {
    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootBackupRecoveryNotificationProviderFailoverManagerDemo.class,
                args);
    }
}

@ConfigurationProperties(prefix = "app.mail-failover")
record MailFailoverProperties(MailProviderProperties primary,
        MailProviderProperties secondary, int connectTimeoutMs) {}

record MailProviderProperties(String host, int port, String username,
        String password, String from, boolean auth, boolean startTls) {}

@Configuration
class MailFailoverSecurityConfiguration {
    @Bean
    UserDetailsService mailFailoverUsers(JdbcTemplate jdbc) {
        return username -> {
            List<String> hashes = jdbc.query(
                    "SELECT password_hash FROM sb_users WHERE username=?",
                    (rs, row) -> rs.getString(1), username);
            if (hashes.isEmpty()) throw new UsernameNotFoundException("User not found.");
            return User.withUsername(username).password(hashes.get(0))
                    .authorities("MAIL_FAILOVER_OPERATOR").build();
        };
    }

    @Bean
    SecurityFilterChain mailFailoverSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/mail-failover/**").authenticated())
                .httpBasic(Customizer.withDefaults()).build();
    }
}

record MailFailoverSendRequest(@Email @NotBlank @Size(max = 254) String recipient,
        @NotBlank @Size(max = 180) String subject,
        @NotBlank @Size(max = 10000) String body) {}

record MailProviderStatus(String provider, String host, int port,
        boolean reachable, long latencyMs, Instant checkedAt) {}

record MailFailoverResult(long id, String selectedProvider, String outcome,
        String reason, String safeError, Instant createdAt) {}

record MailFailoverHistory(long id, String selectedProvider, String outcome,
        String reason, String safeError, Instant createdAt) {}

@Repository
class MailFailoverRepository {
    private final JdbcTemplate jdbc;

    MailFailoverRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    MailFailoverResult insert(String provider, String outcome, String reason,
            String safeError) {
        return jdbc.queryForObject("""
                INSERT INTO sb_mail_failover_events
                  (selected_provider,outcome,reason,safe_error,created_at)
                VALUES (?,?,?,?,CURRENT_TIMESTAMP)
                RETURNING id,selected_provider,outcome,reason,safe_error,created_at
                """, (rs, row) -> map(rs), provider, outcome, reason, safeError);
    }

    List<MailFailoverHistory> history(int limit) {
        return jdbc.query("""
                SELECT id,selected_provider,outcome,reason,safe_error,created_at
                FROM sb_mail_failover_events
                ORDER BY created_at DESC,id DESC LIMIT ?
                """, (rs, row) -> new MailFailoverHistory(rs.getLong("id"),
                rs.getString("selected_provider"), rs.getString("outcome"),
                rs.getString("reason"), rs.getString("safe_error"),
                instant(rs, "created_at")), limit);
    }

    private static MailFailoverResult map(ResultSet rs) throws SQLException {
        return new MailFailoverResult(rs.getLong("id"),
                rs.getString("selected_provider"), rs.getString("outcome"),
                rs.getString("reason"), rs.getString("safe_error"),
                instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}

@Service
class MailFailoverService {
    private final MailFailoverProperties properties;
    private final MailFailoverRepository repository;

    MailFailoverService(MailFailoverProperties properties,
            MailFailoverRepository repository) {
        this.properties = properties;
        this.repository = repository;
        validateConfiguration(properties.primary(), "primary");
        validateConfiguration(properties.secondary(), "secondary");
    }

    List<MailProviderStatus> providers() {
        return List.of(probe("PRIMARY", properties.primary()),
                probe("SECONDARY", properties.secondary()));
    }

    MailFailoverResult send(MailFailoverSendRequest request) {
        MailProviderStatus primaryStatus = probe("PRIMARY", properties.primary());
        String providerName;
        MailProviderProperties selected;
        String reason;

        if (primaryStatus.reachable()) {
            providerName = "PRIMARY";
            selected = properties.primary();
            reason = "Primary provider reachable; selected primary.";
        } else {
            MailProviderStatus secondaryStatus = probe("SECONDARY", properties.secondary());
            if (!secondaryStatus.reachable()) {
                return repository.insert("NONE", "NOT_SENT",
                        "Both configured provider endpoints are unreachable.",
                        "PRIMARY=" + primaryStatus.latencyMs()
                                + "ms; SECONDARY=" + secondaryStatus.latencyMs() + "ms");
            }
            providerName = "SECONDARY";
            selected = properties.secondary();
            reason = "Primary endpoint unreachable before send; selected secondary.";
        }

        try {
            JavaMailSenderImpl sender = createSender(selected);
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(selected.from());
            message.setTo(request.recipient());
            message.setSubject(request.subject());
            message.setText(request.body());
            sender.send(message);
            return repository.insert(providerName, "SUBMITTED_TO_SMTP", reason,
                    null);
        } catch (Exception ex) {
            // No automatic second send: SMTP acceptance may be ambiguous.
            return repository.insert(providerName, "SEND_ERROR_AMBIGUOUS",
                    reason + " SMTP send raised an exception; no automatic failover retry.",
                    safeError(ex));
        }
    }

    List<MailFailoverHistory> history(int limit) {
        return repository.history(Math.max(1, Math.min(limit, 500)));
    }

    private MailProviderStatus probe(String name, MailProviderProperties provider) {
        long start = System.nanoTime();
        int timeout = Math.max(500, Math.min(properties.connectTimeoutMs(), 30000));
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(provider.host(), provider.port()), timeout);
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            return new MailProviderStatus(name, provider.host(), provider.port(),
                    true, elapsed, Instant.now());
        } catch (Exception ex) {
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            return new MailProviderStatus(name, provider.host(), provider.port(),
                    false, elapsed, Instant.now());
        }
    }

    private static JavaMailSenderImpl createSender(MailProviderProperties config) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(config.host());
        sender.setPort(config.port());
        sender.setUsername(config.username());
        sender.setPassword(config.password());
        sender.setProtocol("smtp");
        Properties mail = sender.getJavaMailProperties();
        mail.put("mail.smtp.auth", Boolean.toString(config.auth()));
        mail.put("mail.smtp.starttls.enable", Boolean.toString(config.startTls()));
        mail.put("mail.smtp.connectiontimeout", "5000");
        mail.put("mail.smtp.timeout", "10000");
        mail.put("mail.smtp.writetimeout", "10000");
        return sender;
    }

    private static void validateConfiguration(MailProviderProperties p, String label) {
        if (p == null || p.host() == null || p.host().isBlank()
                || p.port() < 1 || p.port() > 65535
                || p.from() == null || p.from().isBlank()) {
            throw new IllegalStateException("Valid " + label
                    + " SMTP host, port, and from address are required.");
        }
    }

    private static String safeError(Exception ex) {
        String name = ex.getClass().getSimpleName();
        String message = ex.getMessage() == null ? "" : ex.getMessage();
        message = message.replaceAll("[\\r\\n\\t\\p{Cntrl}]", " ");
        message = message.replaceAll(
                "(?i)(password|passwd|token|secret|api[_-]?key)\\s*[:=]\\s*[^ ,;]+",
                "$1=[REDACTED]");
        message = message.replaceAll(
                "(?i)bearer\\s+[a-z0-9._~+/-]+=*", "Bearer [REDACTED]");
        return (name + ": " + message).substring(0,
                Math.min(400, (name + ": " + message).length()));
    }
}

@RestController
@RequestMapping("/api/mail-failover")
class MailFailoverController {
    private final MailFailoverService service;

    MailFailoverController(MailFailoverService service) {
        this.service = service;
    }

    @GetMapping("/providers")
    List<MailProviderStatus> providers() {
        return service.providers();
    }

    @GetMapping("/history")
    List<MailFailoverHistory> history(
            @RequestParam(defaultValue = "100") int limit) {
        return service.history(limit);
    }

    @PostMapping("/send")
    MailFailoverResult send(@Valid @RequestBody MailFailoverSendRequest request) {
        return service.send(request);
    }
}

/*
 * PostgreSQL migration:
 *
 * CREATE TABLE IF NOT EXISTS sb_mail_failover_events (
 *   id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
 *   selected_provider VARCHAR(16) NOT NULL
 *     CHECK (selected_provider IN ('PRIMARY','SECONDARY','NONE')),
 *   outcome VARCHAR(32) NOT NULL
 *     CHECK (outcome IN ('SUBMITTED_TO_SMTP','SEND_ERROR_AMBIGUOUS','NOT_SENT')),
 *   reason VARCHAR(500) NOT NULL,
 *   safe_error VARCHAR(400),
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_mail_failover_events_created
 *   ON sb_mail_failover_events(created_at DESC);
 *
 * Production notes:
 * - Use TLS with certificate validation and provider-specific SMTP settings.
 * - Require authenticated, role-scoped access to the send endpoint; consider
 *   removing it and invoking the service only from a trusted dispatch worker.
 * - Validate recipient authorization and apply rate limits and quotas.
 * - Never expose provider passwords through status/history APIs.
 * - Do not fail over after an ambiguous send exception without an idempotent
 *   provider API or a delivery-status reconciliation mechanism.
 * - The provider TCP probe is a point-in-time check and may race with the send.
 * - This sample records the final routing result, not every low-level SMTP
 *   protocol response. Integrate with Program 243's attempt audit for that.
 * - Ensure database credentials and SMTP secrets are supplied externally.
 */
