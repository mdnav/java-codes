/*
 * Program 197: JDBC Function Spring Boot JWT Authentication Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-security
 *   org.springframework.boot:spring-boot-starter-validation
 *   org.springframework.boot:spring-boot-starter-oauth2-resource-server
 *   org.springframework.boot:spring-boot-starter-oauth2-jose
 *   org.postgresql:postgresql (runtime)
 *
 * Use Spring Boot 3.x with Java 17 or later.
 *
 * PostgreSQL function:
 *   CREATE OR REPLACE FUNCTION calculate_value(input_value INTEGER)
 *   RETURNS INTEGER LANGUAGE SQL IMMUTABLE
 *   AS $$ SELECT input_value * 10; $$;
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   app.jwt.secret=${JWT_SECRET}
 *   app.jwt.issuer=java-codes-demo
 *
 * Generate a 256-bit or stronger random secret for local testing, for example:
 *   openssl rand -base64 32
 *
 * Set JWT_SECRET to the generated value. Do not commit it or use a hard-coded
 * production secret. This demo uses HS256 and requires at least 32 UTF-8 bytes.
 *
 * Run: mvn spring-boot:run
 *
 * 1) Authenticate:
 *   POST http://localhost:8080/api/auth/login
 *   Content-Type: application/json
 *   {"username":"viewer","password":"viewer123"}
 *
 * 2) Copy the returned token and call:
 *   GET http://localhost:8080/api/jwt/calculate/12
 *   Authorization: Bearer <token>
 *
 * Demo users are in-memory and intended only for local learning.
 * The login endpoint issues a short-lived JWT. Spring Security's OAuth2
 * Resource Server support validates bearer tokens on protected requests.
 *
 * Production considerations:
 *   - Use a persistent identity provider or user store.
 *   - Rotate and securely manage signing keys; consider asymmetric signing.
 *   - Enforce HTTPS, rate-limit login, and implement account lockout policies.
 *   - Keep access tokens short-lived and design refresh/revocation carefully.
 */

import com.zaxxer.hikari.HikariDataSource;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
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
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

@SpringBootApplication
public class JDBCFunctionSpringBootJWTAuthenticationDemo {

    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootJWTAuthenticationDemo.class, args);
    }
}

@Configuration
class JwtSecurityConfiguration {

    @Value("${app.jwt.secret}")
    private String secret;

    @Value("${app.jwt.issuer:java-codes-demo}")
    private String issuer;

    @Bean
    SecretKey jwtSecretKey() {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalStateException(
                    "JWT_SECRET must contain at least 32 UTF-8 bytes.");
        }
        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey jwtSecretKey) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(jwtSecretKey));
    }

    @Bean
    JwtDecoder jwtDecoder(SecretKey jwtSecretKey) {
        return NimbusJwtDecoder.withSecretKey(jwtSecretKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService userDetailsService(PasswordEncoder encoder) {
        UserDetails viewer = User.withUsername("viewer")
                .password(encoder.encode("viewer123"))
                .roles("USER")
                .build();

        UserDetails admin = User.withUsername("admin")
                .password(encoder.encode("admin123"))
                .roles("ADMIN")
                .build();

        return new InMemoryUserDetailsManager(viewer, admin);
    }

    @Bean
    AuthenticationManager authenticationManager(
            AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        JwtGrantedAuthoritiesConverter authoritiesConverter =
                new JwtGrantedAuthoritiesConverter();
        authoritiesConverter.setAuthoritiesClaimName("scope");
        authoritiesConverter.setAuthorityPrefix("SCOPE_");

        JwtAuthenticationConverter jwtConverter =
                new JwtAuthenticationConverter();
        jwtConverter.setJwtGrantedAuthoritiesConverter(authoritiesConverter);

        return http
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/login").permitAll()
                        .requestMatchers("/api/jwt/admin/**").hasAuthority("SCOPE_ADMIN")
                        .requestMatchers("/api/jwt/**").hasAuthority("SCOPE_USER")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtConverter)))
                .build();
    }

    @Bean
    String jwtIssuer() {
        return issuer;
    }
}

record LoginRequest(
        @NotBlank String username,
        @NotBlank String password) {
}

record TokenResponse(String accessToken, String tokenType, long expiresInSeconds) {
}

@RestController
@RequestMapping("/api/auth")
class JwtAuthenticationController {

    private final AuthenticationManager authenticationManager;
    private final JwtEncoder jwtEncoder;
    private final String issuer;

    JwtAuthenticationController(AuthenticationManager authenticationManager,
                                 JwtEncoder jwtEncoder,
                                 String jwtIssuer) {
        this.authenticationManager = authenticationManager;
        this.jwtEncoder = jwtEncoder;
        this.issuer = jwtIssuer;
    }

    @PostMapping("/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest request) {
        Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(
                        request.username(), request.password()));

        List<String> roles = authentication.getAuthorities().stream()
                .map(authority -> authority.getAuthority())
                .toList();

        Instant now = Instant.now();
        long lifetimeSeconds = 900;
        String scope = roles.stream()
                .map(role -> role.startsWith("ROLE_")
                        ? role.substring(5) : role)
                .reduce((left, right) -> left + " " + right)
                .orElse("USER");

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .subject(authentication.getName())
                .issuedAt(now)
                .expiresAt(now.plus(lifetimeSeconds, ChronoUnit.SECONDS))
                .claim("scope", scope)
                .build();

        String token = jwtEncoder.encode(
                JwtEncoderParameters.from(claims)).getTokenValue();

        return new TokenResponse(token, "Bearer", lifetimeSeconds);
    }
}

@Service
class JwtProtectedCalculationService {

    private final JdbcTemplate jdbcTemplate;

    JwtProtectedCalculationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public int calculate(int input) {
        Integer result = jdbcTemplate.queryForObject(
                "SELECT calculate_value(?)", Integer.class, input);
        if (result == null) {
            throw new IllegalStateException("Database function returned NULL.");
        }
        return result;
    }
}

@RestController
@RequestMapping("/api/jwt")
class JwtProtectedCalculationController {

    private final JwtProtectedCalculationService service;
    private final HikariDataSource dataSource;

    JwtProtectedCalculationController(JwtProtectedCalculationService service,
                                      javax.sql.DataSource dataSource) {
        this.service = service;
        if (!(dataSource instanceof HikariDataSource hikari)) {
            throw new IllegalStateException("Expected HikariCP DataSource.");
        }
        this.dataSource = hikari;
    }

    @GetMapping("/calculate/{input}")
    public Map<String, Object> calculate(@PathVariable int input,
                                         Authentication authentication) {
        return Map.of(
                "username", authentication.getName(),
                "input", input,
                "result", service.calculate(input));
    }

    @GetMapping("/admin/pool")
    public Map<String, Object> poolMetrics(Authentication authentication) {
        var pool = dataSource.getHikariPoolMXBean();
        if (pool == null) {
            return Map.of("username", authentication.getName(),
                    "status", "Pool metrics unavailable");
        }
        return Map.of(
                "username", authentication.getName(),
                "activeConnections", pool.getActiveConnections(),
                "idleConnections", pool.getIdleConnections(),
                "totalConnections", pool.getTotalConnections());
    }
}

@RestControllerAdvice
class JwtApiExceptionHandler {

    @ExceptionHandler(org.springframework.security.core.AuthenticationException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public Map<String, String> handleAuthenticationFailure() {
        return Map.of("error", "Authentication failed.");
    }
}
