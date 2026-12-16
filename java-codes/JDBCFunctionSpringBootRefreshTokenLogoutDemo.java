/*
 * Program 201: JDBC Function Spring Boot Refresh Token and Logout System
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
 * Generate a signing secret with: openssl rand -base64 32
 * Set DB_URL, DB_USER, DB_PASSWORD and JWT_SECRET as environment variables.
 * JWT_SECRET must contain at least 32 UTF-8 bytes. Never commit it.
 *
 * Endpoints:
 *   POST /api/session/register
 *   POST /api/session/login
 *   POST /api/session/refresh
 *   POST /api/session/logout
 *   GET  /api/session/me
 *
 * Register body:
 *   {"username":"learner","password":"StrongPass123"}
 *
 * Login/refresh body:
 *   {"username":"learner","password":"StrongPass123"}
 *   {"refreshToken":"<opaque refresh token>"}
 *
 * Protected endpoint header:
 *   Authorization: Bearer <access token>
 *
 * Token design:
 *   - Access JWT lifetime: 15 minutes.
 *   - Refresh token: cryptographically random opaque value.
 *   - Only a SHA-256 hash of the refresh token is stored in PostgreSQL.
 *   - Refresh tokens rotate on use; the previous token is revoked atomically.
 *   - Logout revokes the submitted refresh token.
 *
 * Important limitation:
 *   This educational implementation stores refresh tokens as hashed values,
 *   but does not implement refresh-token reuse detection across token families,
 *   device/session management, or immediate access-JWT revocation. Access JWTs
 *   remain valid until expiry. Use a mature identity provider or extend these
 *   controls before production deployment.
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
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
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
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@SpringBootApplication
public class JDBCFunctionSpringBootRefreshTokenLogoutDemo {
    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootRefreshTokenLogoutDemo.class, args);
    }
}

@Configuration
class SessionSecurityConfiguration {

    @Value("${app.jwt.secret}")
    private String secret;

    @Bean
    SecretKey sessionSigningKey() {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException("JWT_SECRET must contain at least 32 UTF-8 bytes.");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder sessionJwtEncoder(SecretKey sessionSigningKey) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(sessionSigningKey));
    }

    @Bean
    JwtDecoder sessionJwtDecoder(SecretKey sessionSigningKey) {
        return NimbusJwtDecoder.withSecretKey(sessionSigningKey)
                .macAlgorithm(MacAlgorithm.HS256).build();
    }

    @Bean
    PasswordEncoder sessionPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService sessionUserDetailsService(SessionRepository repository) {
        return username -> repository.findUser(username)
                .map(user -> User.withUsername(user.username())
                        .password(user.passwordHash())
                        .authorities(new SimpleGrantedAuthority(user.role()))
                        .build())
                .orElseThrow(() -> new UsernameNotFoundException("Invalid credentials."));
    }

    @Bean
    AuthenticationManager sessionAuthenticationManager(
            AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    @Bean
    SecurityFilterChain sessionSecurityFilterChain(HttpSecurity http) throws Exception {
        JwtGrantedAuthoritiesConverter roles = new JwtGrantedAuthoritiesConverter();
        roles.setAuthoritiesClaimName("authorities");
        roles.setAuthorityPrefix("");

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(roles);

        return http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/session/register",
                                "/api/session/login",
                                "/api/session/refresh",
                                "/api/session/logout").permitAll()
                        .requestMatchers("/api/session/**").authenticated()
                        .anyRequest().permitAll())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(converter)))
                .build();
    }
}

record SessionUser(String username, String passwordHash, String role) {}
record RefreshTokenRecord(long id, String username, Instant expiresAt, boolean revoked) {}

@Repository
class SessionRepository {
    private final JdbcTemplate jdbc;

    SessionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void createUser(String username, String passwordHash) {
        jdbc.update("INSERT INTO session_users(username,password_hash,role) "
                + "VALUES (?,?,'ROLE_USER')", username, passwordHash);
    }

    public Optional<SessionUser> findUser(String username) {
        return jdbc.query("SELECT username,password_hash,role FROM session_users "
                        + "WHERE username = ?",
                rs -> rs.next() ? Optional.of(new SessionUser(
                        rs.getString("username"), rs.getString("password_hash"),
                        rs.getString("role"))) : Optional.empty(), username);
    }

    public void saveRefreshToken(String tokenHash, String username, Instant expiresAt) {
        jdbc.update("INSERT INTO session_refresh_tokens(token_hash,username,expires_at) "
                + "VALUES (?,?,?)", tokenHash, username, java.sql.Timestamp.from(expiresAt));
    }

    public Optional<RefreshTokenRecord> findRefreshTokenForUpdate(String tokenHash) {
        return jdbc.query("SELECT id,username,expires_at,revoked "
                        + "FROM session_refresh_tokens WHERE token_hash = ? FOR UPDATE",
                rs -> rs.next() ? Optional.of(new RefreshTokenRecord(
                        rs.getLong("id"), rs.getString("username"),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getBoolean("revoked"))) : Optional.empty(), tokenHash);
    }

    public void revoke(long id) {
        jdbc.update("UPDATE session_refresh_tokens SET revoked = TRUE, "
                + "revoked_at = CURRENT_TIMESTAMP WHERE id = ? AND revoked = FALSE", id);
    }

    public int revokeByHash(String tokenHash) {
        return jdbc.update("UPDATE session_refresh_tokens SET revoked = TRUE, "
                + "revoked_at = CURRENT_TIMESTAMP WHERE token_hash = ? AND revoked = FALSE",
                tokenHash);
    }
}

record SessionRegisterRequest(
        @NotBlank @Size(min = 3, max = 40)
        @Pattern(regexp = "^[A-Za-z0-9_]+$") String username,
        @NotBlank @Size(min = 10, max = 72) String password) {}

record SessionLoginRequest(@NotBlank String username, @NotBlank String password) {}
record RefreshRequest(@NotBlank String refreshToken) {}
record SessionTokenResponse(String accessToken, String refreshToken,
                            String tokenType, long accessExpiresInSeconds,
                            long refreshExpiresInSeconds) {}

@Service
class SessionTokenService {
    private static final long ACCESS_TTL_SECONDS = 900;
    private static final long REFRESH_TTL_SECONDS = 60L * 60 * 24 * 7;

    private final SessionRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtEncoder jwtEncoder;
    private final String issuer;
    private final SecureRandom secureRandom = new SecureRandom();

    SessionTokenService(SessionRepository repository, PasswordEncoder passwordEncoder,
                        AuthenticationManager authenticationManager, JwtEncoder jwtEncoder,
                        @Value("${app.jwt.issuer:java-codes-demo}") String issuer) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.authenticationManager = authenticationManager;
        this.jwtEncoder = jwtEncoder;
        this.issuer = issuer;
    }

    public void register(SessionRegisterRequest request) {
        repository.createUser(request.username(), passwordEncoder.encode(request.password()));
    }

    public SessionTokenResponse login(SessionLoginRequest request) {
        Authentication auth = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(request.username(), request.password()));
        List<String> authorities = auth.getAuthorities().stream()
                .map(a -> a.getAuthority()).toList();
        return issueTokenPair(auth.getName(), authorities);
    }

    @Transactional
    public SessionTokenResponse refresh(String rawRefreshToken) {
        String hash = sha256(rawRefreshToken);
        RefreshTokenRecord stored = repository.findRefreshTokenForUpdate(hash)
                .orElseThrow(InvalidRefreshTokenException::new);

        if (stored.revoked() || !stored.expiresAt().isAfter(Instant.now())) {
            throw new InvalidRefreshTokenException();
        }

        // Rotate inside one transaction: revoke the old token and persist a new one.
        repository.revoke(stored.id());
        SessionUser user = repository.findUser(stored.username())
                .orElseThrow(InvalidRefreshTokenException::new);
        return issueTokenPair(user.username(), List.of(user.role()));
    }

    @Transactional
    public void logout(String rawRefreshToken) {
        // Idempotent: unknown or already revoked tokens do not disclose account data.
        repository.revokeByHash(sha256(rawRefreshToken));
    }

    private SessionTokenResponse issueTokenPair(String username, List<String> authorities) {
        Instant now = Instant.now();
        String access = jwtEncoder.encode(JwtEncoderParameters.from(
                JwtClaimsSet.builder().issuer(issuer).subject(username)
                        .issuedAt(now).expiresAt(now.plus(ACCESS_TTL_SECONDS, ChronoUnit.SECONDS))
                        .claim("authorities", authorities).build())).getTokenValue();

        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        Instant refreshExpiry = now.plus(REFRESH_TTL_SECONDS, ChronoUnit.SECONDS);
        repository.saveRefreshToken(sha256(refresh), username, refreshExpiry);

        return new SessionTokenResponse(access, refresh, "Bearer",
                ACCESS_TTL_SECONDS, REFRESH_TTL_SECONDS);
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

class InvalidRefreshTokenException extends RuntimeException {
    InvalidRefreshTokenException() {
        super("Refresh token is invalid, expired or revoked.");
    }
}

@RestController
@RequestMapping("/api/session")
class SessionController {
    private final SessionTokenService service;

    SessionController(SessionTokenService service) {
        this.service = service;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> register(@Valid @RequestBody SessionRegisterRequest request) {
        try {
            service.register(request);
            return Map.of("message", "Registration successful.");
        } catch (DuplicateKeyException exception) {
            throw new DuplicateSessionUsernameException();
        }
    }

    @PostMapping("/login")
    public SessionTokenResponse login(@Valid @RequestBody SessionLoginRequest request) {
        return service.login(request);
    }

    @PostMapping("/refresh")
    public SessionTokenResponse refresh(@Valid @RequestBody RefreshRequest request) {
        return service.refresh(request.refreshToken());
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@Valid @RequestBody RefreshRequest request) {
        service.logout(request.refreshToken());
    }

    @GetMapping("/me")
    public Map<String, Object> me(Authentication authentication) {
        return Map.of("username", authentication.getName(),
                "authorities", authentication.getAuthorities().stream()
                        .map(a -> a.getAuthority()).toList());
    }
}

class DuplicateSessionUsernameException extends RuntimeException {}

@RestControllerAdvice
class SessionExceptionHandler {
    @ExceptionHandler(DuplicateSessionUsernameException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> duplicateUsername() {
        return Map.of("error", "Username is already registered.");
    }

    @ExceptionHandler(InvalidRefreshTokenException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public Map<String, String> invalidRefreshToken() {
        return Map.of("error", "Refresh token is invalid, expired or revoked.");
    }

    @ExceptionHandler(org.springframework.security.authentication.BadCredentialsException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public Map<String, String> invalidLogin() {
        return Map.of("error", "Invalid username or password.");
    }
}

/*
 * Create src/main/resources/schema.sql:
 *
 * CREATE TABLE IF NOT EXISTS session_users (
 *   id BIGSERIAL PRIMARY KEY,
 *   username VARCHAR(40) NOT NULL UNIQUE,
 *   password_hash VARCHAR(100) NOT NULL,
 *   role VARCHAR(30) NOT NULL DEFAULT 'ROLE_USER',
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   CHECK (role IN ('ROLE_USER','ROLE_ADMIN'))
 * );
 *
 * CREATE TABLE IF NOT EXISTS session_refresh_tokens (
 *   id BIGSERIAL PRIMARY KEY,
 *   token_hash VARCHAR(64) NOT NULL UNIQUE,
 *   username VARCHAR(40) NOT NULL REFERENCES session_users(username),
 *   expires_at TIMESTAMPTZ NOT NULL,
 *   revoked BOOLEAN NOT NULL DEFAULT FALSE,
 *   created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
 *   revoked_at TIMESTAMPTZ
 * );
 *
 * CREATE INDEX IF NOT EXISTS idx_refresh_tokens_username
 *   ON session_refresh_tokens(username);
 *
 * Operational notes:
 * - Store refresh tokens securely on clients (HttpOnly, Secure, SameSite cookies
 *   are generally preferable for browser apps, with CSRF protections as needed).
 * - Clean up expired/revoked records periodically.
 * - A stronger implementation should track token families and revoke the family
 *   on refresh-token reuse, plus support administrative session revocation.
 * - Consider signing JWTs asymmetrically when multiple services validate them.
 */
