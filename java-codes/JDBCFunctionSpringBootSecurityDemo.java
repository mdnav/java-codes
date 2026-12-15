/*
 * Program 196: JDBC Function Spring Boot Security Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-security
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
 *
 * Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Run: mvn spring-boot:run
 *
 * Demo users (in-memory; demonstration only):
 *   viewer / viewer123  -> ROLE_USER
 *   admin  / admin123   -> ROLE_ADMIN
 *
 * Test with curl:
 *   curl -u viewer:viewer123 http://localhost:8080/api/secure/calculate/12
 *   curl -u admin:admin123 http://localhost:8080/api/secure/admin/pool
 *
 * The viewer can use the calculation endpoint but cannot access the admin
 * endpoint. Unauthenticated requests receive HTTP 401; insufficient roles
 * receive HTTP 403.
 *
 * Security notes:
 *   - In-memory users and demo passwords are for local learning only.
 *   - Use a persistent user store, adaptive password hashing, TLS, secret
 *     management, and a suitable authentication flow in production.
 *   - CSRF is disabled here only because this stateless demo uses HTTP Basic
 *     for API clients. Reassess CSRF before using browser cookie sessions.
 */

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ResponseStatus;

@SpringBootApplication
public class JDBCFunctionSpringBootSecurityDemo {

    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootSecurityDemo.class, args);
    }
}

@Configuration
@EnableMethodSecurity
class ApiSecurityConfiguration {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/secure/calculate/**")
                        .hasAnyRole("USER", "ADMIN")
                        .requestMatchers("/api/secure/admin/**")
                        .hasRole("ADMIN")
                        .anyRequest().authenticated()
                )
                .httpBasic(Customizer.withDefaults())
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
}

@Service
class SecureDatabaseFunctionService {

    private final JdbcTemplate jdbcTemplate;

    SecureDatabaseFunctionService(JdbcTemplate jdbcTemplate) {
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
@RequestMapping("/api/secure")
class SecureCalculationController {

    private final SecureDatabaseFunctionService service;
    private final HikariDataSource dataSource;

    SecureCalculationController(SecureDatabaseFunctionService service,
                                javax.sql.DataSource dataSource) {
        this.service = service;
        if (!(dataSource instanceof HikariDataSource hikariDataSource)) {
            throw new IllegalStateException("Expected HikariCP DataSource.");
        }
        this.dataSource = hikariDataSource;
    }

    @GetMapping("/calculate/{input}")
    public SecureCalculationResponse calculate(@PathVariable int input) {
        return new SecureCalculationResponse(input, service.calculate(input));
    }

    @GetMapping("/admin/pool")
    public PoolStatusResponse poolStatus() {
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();

        if (pool == null) {
            return new PoolStatusResponse(-1, -1, -1,
                    "Pool metrics are not available.");
        }

        return new PoolStatusResponse(
                pool.getActiveConnections(),
                pool.getIdleConnections(),
                pool.getTotalConnections(),
                "ADMIN_ACCESS_GRANTED"
        );
    }
}

record SecureCalculationResponse(int input, int result) {
}

record PoolStatusResponse(int activeConnections,
                          int idleConnections,
                          int totalConnections,
                          String status) {
}
