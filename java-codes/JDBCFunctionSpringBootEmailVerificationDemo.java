/*
 * Program 202: JDBC Function Spring Boot Email Verification System
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-security
 *   org.springframework.boot:spring-boot-starter-validation
 *   org.springframework.boot:spring-boot-starter-mail
 *   org.postgresql:postgresql (runtime)
 *
 * Use Spring Boot 3.x with Java 17 or later.
 *
 * application.properties (configure with environment variables):
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *   spring.mail.host=${MAIL_HOST}
 *   spring.mail.port=${MAIL_PORT:587}
 *   spring.mail.username=${MAIL_USER}
 *   spring.mail.password=${MAIL_PASSWORD}
 *   spring.mail.properties.mail.smtp.auth=true
 *   spring.mail.properties.mail.smtp.starttls.enable=true
 *   app.verification.base-url=${APP_BASE_URL:http://localhost:8080}
 *   app.verification.token-ttl-minutes=30
 *
 * Configure DB_URL, DB_USER, DB_PASSWORD, MAIL_HOST, MAIL_USER,
 * MAIL_PASSWORD and a valid sender account in your environment.
 *
 * Endpoints:
 *   POST /api/verification/register
 *     {"username":"learner","email":"learner@example.com",
 *      "password":"StrongPass123"}
 *   GET /api/verification/confirm?token=<token>
 *   POST /api/verification/resend
 *     {"email":"learner@example.com"}
 *
 * This demo intentionally does not expose an account login endpoint.
 * Integrate its enabled-account check into your authentication provider.
 *
 * Security notes:
 *   - A random, single-use token is generated; only its SHA-256 hash is stored.
 *   - Tokens expire after 30 minutes and are consumed transactionally.
 *   - Resending invalidates existing unconsumed tokens for that account.
 *   - Registration and resend responses avoid confirming whether an email
 *     address already has an account.
 *   - Use HTTPS in production and never log or store raw verification tokens.
 *   - Add rate limiting, abuse monitoring, email bounce handling and migrations.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

@SpringBootApplication
public class JDBCFunctionSpringBootEmailVerificationDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootEmailVerificationDemo.class, args);
    }
}

@Configuration
class EmailVerificationConfiguration {
    @Bean
    PasswordEncoder verificationPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }
}

record VerificationRegistrationRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Email @Size(max = 254) String email,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record ResendVerificationRequest(
        @NotBlank @Email @Size(max = 254) String email) {}

record VerificationAccount(long id, String username, String email,
                           String passwordHash, boolean enabled) {}

record VerificationToken(long id, long userId, Instant expiresAt,
                         boolean consumed) {}

@Repository
class EmailVerificationRepository {
    private final JdbcTemplate jdbc;

    EmailVerificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createAccount(String username, String email, String passwordHash) {
        jdbc.update("INSERT INTO verification_users(username,email,password_hash,enabled) "
                + "VALUES (?,?,?,FALSE)", username, email, passwordHash);
    }

    public Optional<VerificationAccount> findByEmail(String email) {
        return jdbc.query("SELECT id,username,email,password_hash,enabled "
                        + "FROM verification_users WHERE LOWER(email)=LOWER(?)",
                rs -> rs.next() ? Optional.of(new VerificationAccount(
                        rs.getLong("id"), rs.getString("username"),
                        rs.getString("email"), rs.getString("password_hash"),
                        rs.getBoolean("enabled"))) : Optional.empty(), email);
    }

    public Optional<VerificationAccount> findById(long id) {
        return jdbc.query("SELECT id,username,email,password_hash,enabled "
                        + "FROM verification_users WHERE id=?",
                rs -> rs.next() ? Optional.of(new VerificationAccount(
                        rs.getLong("id"), rs.getString("username"),
                        rs.getString("email"), rs.getString("password_hash"),
                        rs.getBoolean("enabled"))) : Optional.empty(), id);
    }

    public void saveToken(long userId, String tokenHash, Instant expiresAt) {
        jdbc.update("INSERT INTO email_verification_tokens(user_id,token_hash,expires_at) "
                + "VALUES (?,?,?)", userId, tokenHash,
                java.sql.Timestamp.from(expiresAt));
    }

    public void invalidateOutstandingTokens(long userId) {
        jdbc.update("UPDATE email_verification_tokens SET consumed=TRUE "
                + "WHERE user_id=? AND consumed=FALSE", userId);
    }

    public Optional<VerificationToken> findTokenForUpdate(String hash) {
        return jdbc.query("SELECT id,user_id,expires_at,consumed "
                        + "FROM email_verification_tokens WHERE token_hash=? FOR UPDATE",
                rs -> rs.next() ? Optional.of(new VerificationToken(
                        rs.getLong("id"), rs.getLong("user_id"),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getBoolean("consumed"))) : Optional.empty(), hash);
    }

    public void consumeToken(long tokenId) {
        jdbc.update("UPDATE email_verification_tokens SET consumed=TRUE, "
                + "consumed_at=CURRENT_TIMESTAMP WHERE id=? AND consumed=FALSE",
                tokenId);
    }

    public void enableAccount(long userId) {
        jdbc.update("UPDATE verification_users SET enabled=TRUE "
                + "WHERE id=?", userId);
    }
}

@Service
class EmailVerificationService {
    private final EmailVerificationRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final JavaMailSender mailSender;
    private final SecureRandom secureRandom = new SecureRandom();
    private final String baseUrl;
    private final long ttlMinutes;

    EmailVerificationService(EmailVerificationRepository repository,
                             PasswordEncoder passwordEncoder,
                             JavaMailSender mailSender,
                             @Value("${app.verification.base-url}") String baseUrl,
                             @Value("${app.verification.token-ttl-minutes:30}") long ttlMinutes) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.mailSender = mailSender;
        this.baseUrl = baseUrl;
        this.ttlMinutes = ttlMinutes;
    }

    @Transactional
    public void register(VerificationRegistrationRequest request) {
        try {
            repository.createAccount(request.username(), request.email(),
                    passwordEncoder.encode(request.password()));
        } catch (DuplicateKeyException exception) {
            // Do not disclose whether username or email is already registered.
            return;
        }

        VerificationAccount account = repository.findByEmail(request.email())
                .orElseThrow(() -> new IllegalStateException("New account was not found."));
        sendNewVerification(account);
    }

    @Transactional
    public void resend(String email) {
        repository.findByEmail(email)
                .filter(account -> !account.enabled())
                .ifPresent(this::sendNewVerification);
    }

    @Transactional
    public void confirm(String rawToken) {
        String hash = sha256(rawToken);
        VerificationToken token = repository.findTokenForUpdate(hash)
                .orElseThrow(InvalidVerificationTokenException::new);

        if (token.consumed() || !token.expiresAt().isAfter(Instant.now())) {
            throw new InvalidVerificationTokenException();
        }

        repository.consumeToken(token.id());
        repository.enableAccount(token.userId());
    }

    private void sendNewVerification(VerificationAccount account) {
        repository.invalidateOutstandingTokens(account.id());

        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        String rawToken = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(bytes);

        repository.saveToken(account.id(), sha256(rawToken),
                Instant.now().plus(ttlMinutes, ChronoUnit.MINUTES));

        String link = UriComponentsBuilder.fromUriString(baseUrl)
                .path("/api/verification/confirm")
                .queryParam("token", rawToken)
                .build().toUriString();

        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(account.email());
        message.setSubject("Verify your email address");
        message.setText("Use this one-time link to verify your email address. "
                + "It expires in " + ttlMinutes + " minutes:\n\n" + link
                + "\n\nIf you did not create this account, you can ignore this email.");
        mailSender.send(message);
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }
}

class InvalidVerificationTokenException extends RuntimeException {
    InvalidVerificationTokenException() {
        super("Verification token is invalid, expired or already used.");
    }
}

@RestController
@RequestMapping("/api/verification")
class EmailVerificationController {
    private final EmailVerificationService service;

    EmailVerificationController(EmailVerificationService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, String> register(
            @Valid @RequestBody VerificationRegistrationRequest request) {
        service.register(request);
        return Map.of("message",
                "If the registration details can be used, a verification email will be sent.");
    }

    @GetMapping("/confirm")
    public Map<String, String> confirm(@RequestParam @NotBlank String token) {
        service.confirm(token);
        return Map.of("message", "Email verified. Your account is now enabled.");
    }

    @PostMapping("/resend")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, String> resend(
            @Valid @RequestBody ResendVerificationRequest request) {
        service.resend(request.email());
        return Map.of("message",
                "If an unverified account exists for that address, a new email will be sent.");
    }
}

@RestControllerAdvice
class EmailVerificationExceptionHandler {
    @ExceptionHandler(InvalidVerificationTokenException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidToken() {
        return Map.of("error",
                "Verification link is invalid, expired or already used. Request a new link.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS verification_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   email VARCHAR(254) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   enabled BOOLEAN NOT NULL DEFAULT FALSE,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS email_verification_tokens (
 *   id BIGSERIAL PRIMARY KEY,
 *   user_id BIGINT NOT NULL REFERENCES verification_users(id),
 *   token_hash VARCHAR(64) NOT NULL UNIQUE,
 *   expires_at TIMESTAMPTZ NOT NULL,
 *   consumed BOOLEAN NOT NULL DEFAULT FALSE,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   consumed_at TIMESTAMPTZ
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_verification_tokens_user
 *   ON email_verification_tokens(user_id);
 *
 * Before allowing login, ensure your UserDetailsService rejects accounts
 * where enabled=false. This example stores the enabled flag for that integration.
 *
 * Production improvement: send mail through an outbox/queue after the database
 * transaction commits. SMTP delivery cannot participate atomically in a JDBC
 * transaction; a delivery failure may require a resend.
 */
