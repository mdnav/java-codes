/*
 * Program 199: JDBC Function Spring Boot User Registration and Login Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-security
 *   org.springframework.boot:spring-boot-starter-validation
 *   org.postgresql:postgresql (runtime)
 *
 * Use Spring Boot 3.x with Java 17 or later.
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *
 * Environment variables: DB_URL, DB_USER, DB_PASSWORD
 * Run: mvn spring-boot:run
 *
 * Endpoints:
 *   POST /api/users/register
 *     {"username":"naveed","password":"StrongPass123"}
 *   POST /api/users/login
 *     {"username":"naveed","password":"StrongPass123"}
 *   GET /api/users/me  (HTTP Basic in this learning example)
 *
 * Registration stores a BCrypt password hash, never the raw password.
 * The demo uses HTTP Basic for login-protected access to keep the example
 * focused on persistence and password verification. A production system
 * should normally issue short-lived access tokens or use an identity provider.
 *
 * Security notes:
 *   - Use HTTPS, rate limiting, account recovery and email verification.
 *   - Never return password hashes from an API.
 *   - Keep database credentials outside source control.
 *   - Use generic login errors to avoid revealing whether an account exists.
 *   - Add migrations (Flyway/Liquibase) rather than schema.sql for production.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.UserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@SpringBootApplication
public class JDBCFunctionSpringBootUserRegistrationLoginDemo {

    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootUserRegistrationLoginDemo.class, args);
    }
}

@Configuration
class UserAccountSecurityConfiguration {

    @Bean
    PasswordEncoder accountPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService databaseUserDetailsService(UserAccountRepository repository) {
        return username -> repository.findByUsername(username)
                .map(account -> User.withUsername(account.username())
                        .password(account.passwordHash())
                        .roles("USER")
                        .build())
                .orElseThrow(() -> new UsernameNotFoundException(
                        "Invalid username or password."));
    }

    @Bean
    AuthenticationManager accountAuthenticationManager(
            AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    @Bean
    SecurityFilterChain accountSecurityFilterChain(HttpSecurity http)
            throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/users/register",
                                "/api/users/login").permitAll()
                        .requestMatchers("/api/users/me").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}

@Repository
class UserAccountRepository {

    private final JdbcTemplate jdbcTemplate;

    UserAccountRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(String username, String passwordHash) {
        jdbcTemplate.update(
                "INSERT INTO app_users (username, password_hash) VALUES (?, ?)",
                username, passwordHash);
    }

    public java.util.Optional<UserAccount> findByUsername(String username) {
        var results = jdbcTemplate.query(
                "SELECT username, password_hash FROM app_users WHERE username = ?",
                (rs, rowNum) -> new UserAccount(
                        rs.getString("username"),
                        rs.getString("password_hash")),
                username);

        return results.stream().findFirst();
    }
}

record UserAccount(String username, String passwordHash) {
}

record RegistrationRequest(
        @NotBlank
        @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$",
                message = "Username may contain letters, numbers and underscores only")
        String username,

        @NotBlank
        @Size(min = 10, max = 72,
                message = "Password must contain between 10 and 72 characters")
        String password) {
}

record LoginRequest(
        @NotBlank String username,
        @NotBlank String password) {
}

record UserResponse(String username, String message) {
}

@Service
class UserAccountService {

    private final UserAccountRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;

    UserAccountService(UserAccountRepository repository,
                       PasswordEncoder passwordEncoder,
                       AuthenticationManager authenticationManager) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.authenticationManager = authenticationManager;
    }

    public void register(RegistrationRequest request) {
        String passwordHash = passwordEncoder.encode(request.password());
        repository.insert(request.username(), passwordHash);
    }

    public void authenticate(LoginRequest request) {
        authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(
                        request.username(), request.password()));
    }
}

@RestController
@RequestMapping("/api/users")
class UserAccountController {

    private final UserAccountService accountService;

    UserAccountController(UserAccountService accountService) {
        this.accountService = accountService;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public UserResponse register(@Valid @RequestBody RegistrationRequest request) {
        try {
            accountService.register(request);
            return new UserResponse(request.username(),
                    "Account registered successfully.");
        } catch (DuplicateKeyException exception) {
            throw new UsernameAlreadyExistsException();
        }
    }

    @PostMapping("/login")
    public UserResponse login(@Valid @RequestBody LoginRequest request) {
        accountService.authenticate(request);
        return new UserResponse(request.username(),
                "Credentials accepted. Use HTTP Basic for /me in this demo.");
    }

    @GetMapping("/me")
    public UserResponse currentUser(Authentication authentication) {
        return new UserResponse(authentication.getName(),
                "You are authenticated.");
    }
}

class UsernameAlreadyExistsException extends RuntimeException {
    UsernameAlreadyExistsException() {
        super("That username is already registered.");
    }
}

@RestControllerAdvice
class UserAccountExceptionHandler {

    @ExceptionHandler(UsernameAlreadyExistsException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> handleDuplicateUsername(
            UsernameAlreadyExistsException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(org.springframework.security.authentication.BadCredentialsException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public Map<String, String> handleBadCredentials() {
        return Map.of("error", "Invalid username or password.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS app_users (
 *     id BIGSERIAL PRIMARY KEY,
 *     username VARCHAR(40) NOT NULL UNIQUE,
 *     password_hash VARCHAR(100) NOT NULL,
 *     created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
 * );
 *
 * Notes:
 * 1. The table enforces username uniqueness, including concurrent registrations.
 * 2. JDBC uses parameterized SQL to avoid SQL injection.
 * 3. BCrypt hashes passwords with a per-password salt.
 * 4. HTTP Basic sends credentials on each request; use HTTPS only.
 * 5. This educational example does not implement JWT issuance or refresh tokens.
 */
