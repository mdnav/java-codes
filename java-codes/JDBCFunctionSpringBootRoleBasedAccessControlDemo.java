/*
 * Program 198: JDBC Function Spring Boot Role-Based Access Control Demo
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
 * Run: mvn spring-boot:run
 *
 * Demo accounts (in-memory, local learning only):
 *   viewer / viewer123 -> ROLE_USER
 *   operator / operator123 -> ROLE_OPERATOR
 *   admin / admin123 -> ROLE_ADMIN
 *
 * Test with HTTP Basic:
 *   curl -u viewer:viewer123 http://localhost:8080/api/rbac/calculate/5
 *   curl -u operator:operator123 -X POST  *     http://localhost:8080/api/rbac/recalculate/5
 *   curl -u admin:admin123 http://localhost:8080/api/rbac/admin/pool
 *
 * Access policy:
 *   USER:      read calculation result
 *   OPERATOR:  read and execute the recalculation operation
 *   ADMIN:     all above plus pool metrics
 *
 * This is a teaching example. Use a persistent identity store and a suitable
 * authentication mechanism in production. CSRF is disabled here for a
 * stateless API using HTTP Basic; reassess this for browser-based sessions.
 */

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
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
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@SpringBootApplication
public class JDBCFunctionSpringBootRoleBasedAccessControlDemo {

    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootRoleBasedAccessControlDemo.class, args);
    }
}

@Configuration
@EnableMethodSecurity
class RoleBasedSecurityConfiguration {

    @Bean
    SecurityFilterChain rbacSecurityFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/rbac/**").authenticated()
                        .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }

    @Bean
    PasswordEncoder rbacPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService rbacUsers(PasswordEncoder encoder) {
        UserDetails viewer = User.withUsername("viewer")
                .password(encoder.encode("viewer123"))
                .roles("USER")
                .build();

        UserDetails operator = User.withUsername("operator")
                .password(encoder.encode("operator123"))
                .roles("USER", "OPERATOR")
                .build();

        UserDetails admin = User.withUsername("admin")
                .password(encoder.encode("admin123"))
                .roles("USER", "OPERATOR", "ADMIN")
                .build();

        return new InMemoryUserDetailsManager(viewer, operator, admin);
    }
}

@Service
class RbacCalculationService {

    private final JdbcTemplate jdbcTemplate;

    RbacCalculationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PreAuthorize("hasAnyRole('USER', 'OPERATOR', 'ADMIN')")
    public int readCalculation(int input) {
        return invokeDatabaseFunction(input);
    }

    @PreAuthorize("hasAnyRole('OPERATOR', 'ADMIN')")
    public int executeCalculation(int input) {
        return invokeDatabaseFunction(input);
    }

    private int invokeDatabaseFunction(int input) {
        Integer result = jdbcTemplate.queryForObject(
                "SELECT calculate_value(?)", Integer.class, input);

        if (result == null) {
            throw new IllegalStateException("Database function returned NULL.");
        }
        return result;
    }
}

@RestController
@RequestMapping("/api/rbac")
class RbacCalculationController {

    private final RbacCalculationService calculationService;
    private final HikariDataSource dataSource;

    RbacCalculationController(RbacCalculationService calculationService,
                              javax.sql.DataSource dataSource) {
        this.calculationService = calculationService;

        if (!(dataSource instanceof HikariDataSource hikari)) {
            throw new IllegalStateException("Expected HikariCP DataSource.");
        }
        this.dataSource = hikari;
    }

    @GetMapping("/calculate/{input}")
    public Map<String, Object> readCalculation(@PathVariable int input) {
        return Map.of("input", input,
                "result", calculationService.readCalculation(input),
                "permission", "CALCULATION_READ");
    }

    @PostMapping("/recalculate/{input}")
    public Map<String, Object> executeCalculation(@PathVariable int input) {
        return Map.of("input", input,
                "result", calculationService.executeCalculation(input),
                "permission", "CALCULATION_EXECUTE");
    }

    @GetMapping("/admin/pool")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> poolMetrics() {
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();

        if (pool == null) {
            return Map.of("status", "Pool metrics unavailable");
        }

        return Map.of(
                "activeConnections", pool.getActiveConnections(),
                "idleConnections", pool.getIdleConnections(),
                "totalConnections", pool.getTotalConnections(),
                "permission", "POOL_METRICS_READ"
        );
    }
}

@RestControllerAdvice
class RbacApiExceptionHandler {

    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> handleAccessDenied() {
        return Map.of("error", "You do not have permission to access this resource.");
    }
}
