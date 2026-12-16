/*
 * Program 204: JDBC Function Spring Boot Account Lockout and Brute-Force Protection
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-security
 *   org.springframework.boot:spring-boot-starter-validation
 *   org.postgresql:postgresql (runtime)
 *
 * Java 17+, Spring Boot 3.x, Maven and PostgreSQL.
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *   app.login.max-failed-attempts=5
 *   app.login.lock-duration-minutes=15
 *
 * Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Endpoints:
 *   POST /api/lockout/register
 *     {"username":"learner","password":"StrongPass123"}
 *   POST /api/lockout/login
 *     {"username":"learner","password":"StrongPass123"}
 *   GET /api/lockout/status/{username}
 *     (demonstration endpoint; restrict or remove in production)
 *
 * Behavior:
 *   - Five consecutive failed logins trigger a 15-minute lockout by default.
 *   - Successful authentication resets the failure counter.
 *   - Expired lockouts are cleared on the next login attempt.
 *   - Database updates use row locks and transactions to reduce race conditions.
 *
 * Security limitations:
 *   - Account lockout can be abused for denial of service against a victim.
 *     Combine with per-IP/device rate limiting, progressive delays, monitoring,
 *     MFA and safe recovery. Avoid permanent lockouts.
 *   - Do not expose account status to unauthenticated callers in production.
 *   - This demo returns a generic login failure message and does not reveal
 *     whether a username exists or is currently locked.
 */

import jakarta.validation.Valid;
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
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;

@SpringBootApplication
public class JDBCFunctionSpringBootAccountLockoutDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootAccountLockoutDemo.class, args);
    }
}

@Configuration
class AccountLockoutConfiguration {
    @Bean
    PasswordEncoder lockoutPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }
}

record LockoutRegisterRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record LockoutLoginRequest(
        @NotBlank String username,
        @NotBlank String password) {}

record LockoutAccount(long id, String username, String passwordHash,
                      int failedAttempts, Instant lockedUntil) {}

record LoginResult(boolean authenticated, String message) {}

record AccountLockoutStatus(String username, int failedAttempts,
                            boolean locked, Instant lockedUntil) {}

@Repository
class AccountLockoutRepository {
    private final JdbcTemplate jdbc;

    AccountLockoutRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO lockout_users(username,password_hash) VALUES (?,?)",
                username, passwordHash);
    }

    public Optional<LockoutAccount> findByUsernameForUpdate(String username) {
        return jdbc.query("SELECT id,username,password_hash,failed_attempts,locked_until "
                        + "FROM lockout_users WHERE username=? FOR UPDATE",
                rs -> rs.next() ? Optional.of(new LockoutAccount(
                        rs.getLong("id"), rs.getString("username"),
                        rs.getString("password_hash"), rs.getInt("failed_attempts"),
                        rs.getTimestamp("locked_until") == null ? null
                                : rs.getTimestamp("locked_until").toInstant()))
                        : Optional.empty(), username);
    }

    public Optional<LockoutAccount> findByUsername(String username) {
        return jdbc.query("SELECT id,username,password_hash,failed_attempts,locked_until "
                        + "FROM lockout_users WHERE username=?",
                rs -> rs.next() ? Optional.of(new LockoutAccount(
                        rs.getLong("id"), rs.getString("username"),
                        rs.getString("password_hash"), rs.getInt("failed_attempts"),
                        rs.getTimestamp("locked_until") == null ? null
                                : rs.getTimestamp("locked_until").toInstant()))
                        : Optional.empty(), username);
    }

    public void incrementFailures(long userId, int attempts, Instant lockedUntil) {
        jdbc.update("UPDATE lockout_users SET failed_attempts=?,locked_until=? "
                        + "WHERE id=?",
                attempts, lockedUntil == null ? null
                        : java.sql.Timestamp.from(lockedUntil), userId);
    }

    public void resetFailures(long userId) {
        jdbc.update("UPDATE lockout_users SET failed_attempts=0,locked_until=NULL "
                + "WHERE id=?", userId);
    }

    public void clearExpiredLock(long userId) {
        jdbc.update("UPDATE lockout_users SET failed_attempts=0,locked_until=NULL "
                + "WHERE id=?", userId);
    }
}

@Service
class AccountLockoutService {
    private final AccountLockoutRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final int maxAttempts;
    private final long lockMinutes;

    AccountLockoutService(AccountLockoutRepository repository,
                          PasswordEncoder passwordEncoder,
                          @Value("${app.login.max-failed-attempts:5}") int maxAttempts,
                          @Value("${app.login.lock-duration-minutes:15}") long lockMinutes) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.lockMinutes = Math.max(1, lockMinutes);
    }

    public void register(LockoutRegisterRequest request) {
        repository.createUser(request.username(),
                passwordEncoder.encode(request.password()));
    }

    @Transactional
    public LoginResult login(LockoutLoginRequest request) {
        Optional<LockoutAccount> found =
                repository.findByUsernameForUpdate(request.username());

        if (found.isEmpty()) {
            // Perform a BCrypt check even for unknown users to reduce timing clues.
            passwordEncoder.matches(request.password(),
                    "$2a$10$DowJonesDowJonesDowJonesDowJonesDowJonesDowJonesDowJones");
            return failedLogin();
        }

        LockoutAccount account = found.get();
        Instant now = Instant.now();

        if (account.lockedUntil() != null && account.lockedUntil().isAfter(now)) {
            return failedLogin();
        }

        if (account.lockedUntil() != null && !account.lockedUntil().isAfter(now)) {
            repository.clearExpiredLock(account.id());
            account = new LockoutAccount(account.id(), account.username(),
                    account.passwordHash(), 0, null);
        }

        if (passwordEncoder.matches(request.password(), account.passwordHash())) {
            repository.resetFailures(account.id());
            return new LoginResult(true, "Login successful.");
        }

        int failures = account.failedAttempts() + 1;
        Instant lockedUntil = failures >= maxAttempts
                ? now.plus(lockMinutes, ChronoUnit.MINUTES) : null;
        repository.incrementFailures(account.id(), failures, lockedUntil);

        return failedLogin();
    }

    public AccountLockoutStatus status(String username) {
        LockoutAccount account = repository.findByUsername(username)
                .orElseThrow(AccountNotFoundException::new);
        boolean locked = account.lockedUntil() != null
                && account.lockedUntil().isAfter(Instant.now());
        return new AccountLockoutStatus(account.username(),
                account.failedAttempts(), locked,
                locked ? account.lockedUntil() : null);
    }

    private LoginResult failedLogin() {
        return new LoginResult(false, "Login failed. Check credentials or try again later.");
    }
}

class AccountNotFoundException extends RuntimeException {}

@RestController
@RequestMapping("/api/lockout")
class AccountLockoutController {
    private final AccountLockoutService service;

    AccountLockoutController(AccountLockoutService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(
            @Valid @RequestBody LockoutRegisterRequest request) {
        try {
            service.register(request);
            return Map.of("message", "Account created successfully.");
        } catch (DuplicateKeyException exception) {
            return Map.of("message", "Account could not be created with those details.");
        }
    }

    @PostMapping("/login")
    public LoginResult login(@Valid @RequestBody LockoutLoginRequest request) {
        return service.login(request);
    }

    // Demonstration only: protect this endpoint with administrator authorization.
    @GetMapping("/status/{username}")
    public AccountLockoutStatus status(@PathVariable String username) {
        return service.status(username);
    }
}

@RestControllerAdvice
class AccountLockoutExceptionHandler {
    @ExceptionHandler(AccountNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> notFound() {
        return Map.of("error", "Account status is unavailable.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS lockout_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   failed_attempts INTEGER NOT NULL DEFAULT 0 CHECK (failed_attempts >= 0),
 *   locked_until TIMESTAMPTZ,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * Operational notes:
 * - Use a reverse proxy/API gateway or distributed limiter for IP/device limits.
 * - A per-account row lock serializes concurrent login attempts for that user.
 * - Consider a generic response and consistent timing for all failure cases.
 * - The account status endpoint is intentionally included for learning only;
 *   do not leave it publicly accessible.
 */
