/*
 * Program 203: JDBC Function Spring Boot Forgot Password and Password Reset Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-validation
 *   org.springframework.boot:spring-boot-starter-mail
 *   org.springframework.security:spring-security-crypto
 *   org.postgresql:postgresql (runtime)
 *
 * Use Java 17+ and Spring Boot 3.x.
 *
 * application.properties:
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
 *   app.password-reset.base-url=${APP_BASE_URL:http://localhost:8080}
 *   app.password-reset.ttl-minutes=20
 *
 * Environment variables:
 *   DB_URL, DB_USER, DB_PASSWORD, MAIL_HOST, MAIL_USER, MAIL_PASSWORD
 *   APP_BASE_URL
 *
 * Endpoints:
 *   POST /api/password/forgot
 *     {"email":"learner@example.com"}
 *   POST /api/password/reset
 *     {"token":"<token-from-email>","newPassword":"AnotherStrong123"}
 *
 * Forgot-password responses are intentionally generic to avoid account
 * enumeration. Reset tokens are random, single-use, expire after 20 minutes,
 * and are stored only as SHA-256 hashes. Existing outstanding reset tokens
 * are invalidated when a new reset is requested.
 *
 * Production notes:
 *   - Apply rate limits to both endpoints and monitor abuse.
 *   - Send email through an after-commit outbox/queue.
 *   - Revoke existing sessions/refresh tokens after a password reset.
 *   - Notify the account owner after a successful password change.
 *   - Do not reveal whether an email address exists.
 *   - Use HTTPS and secure secret/configuration management.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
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
public class JDBCFunctionSpringBootPasswordResetDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootPasswordResetDemo.class, args);
    }
}

@Configuration
class PasswordResetConfiguration {
    @Bean
    PasswordEncoder resetPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }
}

record ForgotPasswordRequest(
        @NotBlank @Email @Size(max = 254) String email) {}

record ResetPasswordRequest(
        @NotBlank String token,
        @NotBlank @Size(min = 10, max = 72) String newPassword) {}

record ResetAccount(long id, String email) {}

record PasswordResetToken(long id, long userId, Instant expiresAt,
                          boolean consumed) {}

@Repository
class PasswordResetRepository {
    private final JdbcTemplate jdbc;

    PasswordResetRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<ResetAccount> findAccountByEmail(String email) {
        return jdbc.query(
                "SELECT id,email FROM reset_users WHERE LOWER(email)=LOWER(?)",
                rs -> rs.next() ? Optional.of(new ResetAccount(
                        rs.getLong("id"), rs.getString("email"))) : Optional.empty(),
                email);
    }

    public void saveResetToken(long userId, String tokenHash, Instant expiresAt) {
        jdbc.update("INSERT INTO password_reset_tokens(user_id,token_hash,expires_at) "
                        + "VALUES (?,?,?)",
                userId, tokenHash, java.sql.Timestamp.from(expiresAt));
    }

    public void invalidateOutstandingTokens(long userId) {
        jdbc.update("UPDATE password_reset_tokens SET consumed=TRUE "
                + "WHERE user_id=? AND consumed=FALSE", userId);
    }

    public Optional<PasswordResetToken> findTokenForUpdate(String tokenHash) {
        return jdbc.query(
                "SELECT id,user_id,expires_at,consumed FROM password_reset_tokens "
                        + "WHERE token_hash=? FOR UPDATE",
                rs -> rs.next() ? Optional.of(new PasswordResetToken(
                        rs.getLong("id"), rs.getLong("user_id"),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getBoolean("consumed"))) : Optional.empty(),
                tokenHash);
    }

    public void consumeToken(long tokenId) {
        jdbc.update("UPDATE password_reset_tokens SET consumed=TRUE, "
                + "consumed_at=CURRENT_TIMESTAMP WHERE id=? AND consumed=FALSE",
                tokenId);
    }

    public void updatePassword(long userId, String passwordHash) {
        jdbc.update("UPDATE reset_users SET password_hash=?, "
                + "password_changed_at=CURRENT_TIMESTAMP WHERE id=?",
                passwordHash, userId);
    }
}

@Service
class PasswordResetService {
    private final PasswordResetRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final JavaMailSender mailSender;
    private final SecureRandom secureRandom = new SecureRandom();
    private final String baseUrl;
    private final long ttlMinutes;

    PasswordResetService(PasswordResetRepository repository,
                         PasswordEncoder passwordEncoder,
                         JavaMailSender mailSender,
                         @Value("${app.password-reset.base-url}") String baseUrl,
                         @Value("${app.password-reset.ttl-minutes:20}") long ttlMinutes) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.mailSender = mailSender;
        this.baseUrl = baseUrl;
        this.ttlMinutes = ttlMinutes;
    }

    @Transactional
    public void requestReset(String email) {
        repository.findAccountByEmail(email).ifPresent(account -> {
            repository.invalidateOutstandingTokens(account.id());

            byte[] bytes = new byte[32];
            secureRandom.nextBytes(bytes);
            String rawToken = Base64.getUrlEncoder()
                    .withoutPadding().encodeToString(bytes);

            repository.saveResetToken(account.id(), sha256(rawToken),
                    Instant.now().plus(ttlMinutes, ChronoUnit.MINUTES));

            String link = UriComponentsBuilder.fromUriString(baseUrl)
                    .path("/reset-password")
                    .queryParam("token", rawToken)
                    .build().toUriString();

            SimpleMailMessage message = new SimpleMailMessage();
            message.setTo(account.email());
            message.setSubject("Password reset request");
            message.setText("A password reset was requested for your account. "
                    + "Use this one-time link within " + ttlMinutes
                    + " minutes:\n\n" + link
                    + "\n\nIf you did not request this, ignore this email.");
            mailSender.send(message);
        });
    }

    @Transactional
    public void resetPassword(String rawToken, String newPassword) {
        String tokenHash = sha256(rawToken);
        PasswordResetToken token = repository.findTokenForUpdate(tokenHash)
                .orElseThrow(InvalidPasswordResetTokenException::new);

        if (token.consumed() || !token.expiresAt().isAfter(Instant.now())) {
            throw new InvalidPasswordResetTokenException();
        }

        // Consume and update the password in the same database transaction.
        repository.consumeToken(token.id());
        repository.updatePassword(token.userId(),
                passwordEncoder.encode(newPassword));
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

class InvalidPasswordResetTokenException extends RuntimeException {
    InvalidPasswordResetTokenException() {
        super("Password reset token is invalid, expired or already used.");
    }
}

@RestController
@RequestMapping("/api/password")
class PasswordResetController {
    private final PasswordResetService service;

    PasswordResetController(PasswordResetService service) {
        this.service = service;
    }

    @PostMapping("/forgot")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, String> forgot(
            @Valid @RequestBody ForgotPasswordRequest request) {
        service.requestReset(request.email());
        return Map.of("message",
                "If an account exists for that email, password reset instructions will be sent.");
    }

    @PostMapping("/reset")
    public Map<String, String> reset(
            @Valid @RequestBody ResetPasswordRequest request) {
        service.resetPassword(request.token(), request.newPassword());
        return Map.of("message",
                "Password updated successfully. You can now sign in with your new password.");
    }
}

@RestControllerAdvice
class PasswordResetExceptionHandler {
    @ExceptionHandler(InvalidPasswordResetTokenException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidToken() {
        return Map.of("error",
                "Reset link is invalid, expired or already used. Request a new link.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS reset_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   email VARCHAR(254) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   password_changed_at TIMESTAMPTZ,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * CREATE TABLE IF NOT EXISTS password_reset_tokens (
 *   id BIGSERIAL PRIMARY KEY,
 *   user_id BIGINT NOT NULL REFERENCES reset_users(id),
 *   token_hash VARCHAR(64) NOT NULL UNIQUE,
 *   expires_at TIMESTAMPTZ NOT NULL,
 *   consumed BOOLEAN NOT NULL DEFAULT FALSE,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   consumed_at TIMESTAMPTZ
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_password_reset_tokens_user
 *   ON password_reset_tokens(user_id);
 *
 * Integration notes:
 * - Adapt reset_users to the user table from your authentication application.
 * - Ensure the authentication service reads the updated password_hash.
 * - Consider incrementing a user token/session version or revoking all refresh
 *   tokens after a successful reset.
 * - Keep mail delivery outside the database transaction via an outbox in
 *   production, since SMTP cannot roll back with PostgreSQL.
 */
