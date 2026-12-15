/*
 * Program 200: JDBC Function Spring Boot Complete Authentication System
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-security
 *   org.springframework.boot:spring-boot-starter-validation
 *   org.springframework.boot:spring-boot-starter-oauth2-resource-server
 *   org.postgresql:postgresql (runtime)
 *
 * Use Spring Boot 3.x with Java 17 or later.
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.sql.init.mode=always
 *   app.jwt.secret=${JWT_SECRET}
 *   app.jwt.issuer=java-codes-demo
 *
 * Generate a secret (do not commit it):
 *   openssl rand -base64 32
 *
 * Set DB_URL, DB_USER, DB_PASSWORD and JWT_SECRET in the environment.
 * JWT_SECRET must contain at least 32 UTF-8 bytes.
 *
 * Run: mvn spring-boot:run
 *
 * Register:
 *   POST /api/auth/register
 *   {"username":"naveed","password":"StrongPass123"}
 *
 * Login:
 *   POST /api/auth/login
 *   {"username":"naveed","password":"StrongPass123"}
 *
 * Use the returned token:
 *   GET /api/auth/me
 *   Authorization: Bearer <accessToken>
 *
 * Roles:
 *   Registration assigns ROLE_USER.
 *   Admin role assignment must be performed by a trusted administrator
 *   through a controlled process, never by accepting a role from registration.
 *
 * Security notes:
 *   - This demo issues 15-minute HS256 access tokens.
 *   - JWTs are signed, not encrypted; do not put secrets in their claims.
 *   - Logout on the client means discarding the token. Immediate revocation
 *     requires server-side state (e.g. token denylist) or short lifetimes.
 *   - Use HTTPS, rate limiting, secure key management, migrations and
 *     account recovery/verification controls in production.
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
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.provisioning.UserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;

@SpringBootApplication
public class JDBCFunctionSpringBootCompleteAuthenticationSystem {

    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootCompleteAuthenticationSystem.class, args);
    }
}

@Configuration
@EnableMethodSecurity
class CompleteAuthenticationConfiguration {

    @Value("${app.jwt.secret}")
    private String jwtSecret;

    @Value("${app.jwt.issuer:java-codes-demo}")
    private String issuer;

    @Bean
    SecretKey authenticationSigningKey() {
        byte[] bytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException(
                    "JWT_SECRET must contain at least 32 UTF-8 bytes.");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder authenticationJwtEncoder(SecretKey authenticationSigningKey) {
        return new NimbusJwtEncoder(
                new ImmutableSecret<>(authenticationSigningKey));
    }

    @Bean
    JwtDecoder authenticationJwtDecoder(SecretKey authenticationSigningKey) {
        return NimbusJwtDecoder.withSecretKey(authenticationSigningKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }

    @Bean
    PasswordEncoder authenticationPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService databaseBackedUserDetailsService(
            AuthenticationUserRepository repository) {
        return username -> repository.findByUsername(username)
                .map(account -> User.withUsername(account.username())
                        .password(account.passwordHash())
                        .authorities(new SimpleGrantedAuthority(account.role()))
                        .build())
                .orElseThrow(() -> new UsernameNotFoundException(
                        "Invalid username or password."));
    }

    @Bean
    AuthenticationManager authenticationManager(
            AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    @Bean
    SecurityFilterChain authenticationSecurityFilterChain(HttpSecurity http)
            throws Exception {
        JwtGrantedAuthoritiesConverter authoritiesConverter =
                new JwtGrantedAuthoritiesConverter();
        authoritiesConverter.setAuthoritiesClaimName("authorities");
        authoritiesConverter.setAuthorityPrefix("");

        JwtAuthenticationConverter jwtConverter =
                new JwtAuthenticationConverter();
        jwtConverter.setJwtGrantedAuthoritiesConverter(authoritiesConverter);

        return http
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/register",
                                "/api/auth/login").permitAll()
                        .requestMatchers("/api/auth/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/auth/**").authenticated()
                        .anyRequest().permitAll())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtConverter)))
                .build();
    }
}

@Repository
class AuthenticationUserRepository {

    private final JdbcTemplate jdbcTemplate;

    AuthenticationUserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void create(String username, String passwordHash) {
        jdbcTemplate.update(
                "INSERT INTO app_auth_users (username, password_hash, role) "
                        + "VALUES (?, ?, 'ROLE_USER')",
                username, passwordHash);
    }

    public Optional<AuthenticationUser> findByUsername(String username) {
        var rows = jdbcTemplate.query(
                "SELECT username, password_hash, role "
                        + "FROM app_auth_users WHERE username = ?",
                (rs, rowNum) -> new AuthenticationUser(
                        rs.getString("username"),
                        rs.getString("password_hash"),
                        rs.getString("role")),
                username);
        return rows.stream().findFirst();
    }
}

record AuthenticationUser(String username, String passwordHash, String role) {
}

record AuthRegistrationRequest(
        @NotBlank
        @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$",
                message = "Use letters, numbers and underscores only")
        String username,

        @NotBlank
        @Size(min = 10, max = 72,
                message = "Password must contain 10 to 72 characters")
        String password) {
}

record AuthLoginRequest(
        @NotBlank String username,
        @NotBlank String password) {
}

record AuthTokenResponse(
        String accessToken,
        String tokenType,
        long expiresInSeconds) {
}

@Service
class CompleteAuthenticationService {

    private static final long TOKEN_LIFETIME_SECONDS = 900;

    private final AuthenticationUserRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtEncoder jwtEncoder;
    private final String issuer;

    CompleteAuthenticationService(
            AuthenticationUserRepository repository,
            PasswordEncoder passwordEncoder,
            AuthenticationManager authenticationManager,
            JwtEncoder jwtEncoder,
            @Value("${app.jwt.issuer:java-codes-demo}") String issuer) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.authenticationManager = authenticationManager;
        this.jwtEncoder = jwtEncoder;
        this.issuer = issuer;
    }

    public void register(AuthRegistrationRequest request) {
        repository.create(request.username(),
                passwordEncoder.encode(request.password()));
    }

    public AuthTokenResponse login(AuthLoginRequest request) {
        Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(
                        request.username(), request.password()));

        var authorities = authentication.getAuthorities().stream()
                .map(authority -> authority.getAuthority())
                .toList();

        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .subject(authentication.getName())
                .issuedAt(now)
                .expiresAt(now.plus(TOKEN_LIFETIME_SECONDS, ChronoUnit.SECONDS))
                .claim("authorities", authorities)
                .build();

        String token = jwtEncoder.encode(
                JwtEncoderParameters.from(claims)).getTokenValue();

        return new AuthTokenResponse(token, "Bearer", TOKEN_LIFETIME_SECONDS);
    }
}

@RestController
@RequestMapping("/api/auth")
class CompleteAuthenticationController {

    private final CompleteAuthenticationService authenticationService;

    CompleteAuthenticationController(
            CompleteAuthenticationService authenticationService) {
        this.authenticationService = authenticationService;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(
            @Valid @RequestBody AuthRegistrationRequest request) {
        try {
            authenticationService.register(request);
            return Map.of("username", request.username(),
                    "message", "Registration successful. You can now log in.");
        } catch (DuplicateKeyException exception) {
            throw new DuplicateUsernameException();
        }
    }

    @PostMapping("/login")
    public AuthTokenResponse login(
            @Valid @RequestBody AuthLoginRequest request) {
        return authenticationService.login(request);
    }

    @GetMapping("/me")
    public Map<String, Object> currentUser(Authentication authentication) {
        return Map.of(
                "username", authentication.getName(),
                "authorities", authentication.getAuthorities().stream()
                        .map(authority -> authority.getAuthority())
                        .toList());
    }

    @GetMapping("/admin/status")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public Map<String, String> adminStatus(Authentication authentication) {
        return Map.of("message", "Administrator access granted.",
                "username", authentication.getName());
    }
}

class DuplicateUsernameException extends RuntimeException {
    DuplicateUsernameException() {
        super("That username is already registered.");
    }
}

@RestControllerAdvice
class CompleteAuthenticationExceptionHandler {

    @ExceptionHandler(DuplicateUsernameException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUsername(
            DuplicateUsernameException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(org.springframework.security.authentication.BadCredentialsException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public Map<String, String> invalidCredentials() {
        return Map.of("error", "Invalid username or password.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS app_auth_users (
 *     id BIGSERIAL PRIMARY KEY,
 *     username VARCHAR(40) NOT NULL UNIQUE,
 *     password_hash VARCHAR(100) NOT NULL,
 *     role VARCHAR(30) NOT NULL DEFAULT 'ROLE_USER',
 *     created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *     CONSTRAINT valid_app_role CHECK (role IN ('ROLE_USER', 'ROLE_ADMIN'))
 * );
 *
 * To promote a trusted account to administrator, perform an authenticated,
 * audited administrative operation or a controlled database migration:
 *   UPDATE app_auth_users SET role = 'ROLE_ADMIN' WHERE username = 'admin';
 *
 * Never expose role assignment as a public registration field.
 */
