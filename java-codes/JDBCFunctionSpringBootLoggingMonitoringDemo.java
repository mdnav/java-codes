/*
 * Program 193: JDBC Function Spring Boot Logging and Monitoring Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.postgresql:postgresql (runtime)
 *
 * Use Spring Boot 3.x with Java 17 or later.
 *
 * PostgreSQL function:
 *   CREATE OR REPLACE FUNCTION calculate_value(input_value INTEGER)
 *   RETURNS INTEGER
 *   LANGUAGE SQL
 *   IMMUTABLE
 *   AS $$ SELECT input_value * 10; $$;
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.datasource.hikari.maximum-pool-size=10
 *   management.endpoints.web.exposure.include=health,metrics
 *
 * Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Run: mvn spring-boot:run
 * Test: GET http://localhost:8080/api/monitor/calculate/12
 *
 * Demonstrates:
 *   - SLF4J application logging at INFO and WARN levels.
 *   - Request correlation ID propagation using MDC.
 *   - Request duration and database operation timing.
 *   - HikariCP pool metrics using its MXBean.
 *   - Safe logging: do not log credentials or sensitive request data.
 *
 * For a full production monitoring stack, add Spring Boot Actuator and a
 * metrics registry such as Micrometer Prometheus, then export metrics to
 * your monitoring platform. This example exposes a simple diagnostic endpoint.
 */

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

@SpringBootApplication
public class JDBCFunctionSpringBootLoggingMonitoringDemo {

    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootLoggingMonitoringDemo.class, args);
    }
}

@Component
class RequestCorrelationFilter extends OncePerRequestFilter {

    private static final Logger logger =
            LoggerFactory.getLogger(RequestCorrelationFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain)
            throws ServletException, IOException {
        String correlationId = request.getHeader("X-Correlation-ID");

        if (correlationId == null || correlationId.isBlank()
                || correlationId.length() > 100) {
            correlationId = UUID.randomUUID().toString();
        }

        long startedAt = System.nanoTime();
        MDC.put("correlationId", correlationId);
        response.setHeader("X-Correlation-ID", correlationId);

        try {
            logger.info("HTTP request started: method={}, path={}",
                    request.getMethod(), request.getRequestURI());
            filterChain.doFilter(request, response);
        } finally {
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            logger.info("HTTP request completed: method={}, path={}, status={}, durationMs={}",
                    request.getMethod(), request.getRequestURI(),
                    response.getStatus(), elapsedMs);
            MDC.remove("correlationId");
        }
    }
}

@Service
class MonitoredCalculationService {

    private static final Logger logger =
            LoggerFactory.getLogger(MonitoredCalculationService.class);

    private final JdbcTemplate jdbcTemplate;

    MonitoredCalculationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public int calculate(int input) {
        long startedAt = System.nanoTime();

        try {
            Integer result = jdbcTemplate.queryForObject(
                    "SELECT calculate_value(?)", Integer.class, input);

            if (result == null) {
                throw new IllegalStateException("Database function returned NULL.");
            }

            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            logger.info("Database function completed: operation=calculate_value, "
                    + "durationMs={}, success=true", elapsedMs);
            return result;
        } catch (RuntimeException exception) {
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            logger.warn("Database function failed: operation=calculate_value, "
                    + "durationMs={}, exceptionType={}",
                    elapsedMs, exception.getClass().getSimpleName());
            throw exception;
        }
    }
}

@RestController
@RequestMapping("/api/monitor")
class MonitoringController {

    private final MonitoredCalculationService calculationService;
    private final HikariDataSource dataSource;

    MonitoringController(MonitoredCalculationService calculationService,
                         javax.sql.DataSource dataSource) {
        this.calculationService = calculationService;
        if (!(dataSource instanceof HikariDataSource hikariDataSource)) {
            throw new IllegalStateException("Expected HikariCP DataSource.");
        }
        this.dataSource = hikariDataSource;
    }

    @GetMapping("/calculate/{input}")
    public CalculationMonitoringResponse calculate(@PathVariable int input) {
        int result = calculationService.calculate(input);
        return new CalculationMonitoringResponse(input, result, "SUCCESS");
    }

    @GetMapping("/pool")
    public PoolMetricsResponse poolMetrics() {
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();

        if (pool == null) {
            return new PoolMetricsResponse(-1, -1, -1, -1,
                    "Pool metrics are not currently available.");
        }

        return new PoolMetricsResponse(
                pool.getActiveConnections(),
                pool.getIdleConnections(),
                pool.getTotalConnections(),
                pool.getThreadsAwaitingConnection(),
                "OK"
        );
    }
}

record CalculationMonitoringResponse(int input, int result, String status) {
}

record PoolMetricsResponse(int activeConnections,
                           int idleConnections,
                           int totalConnections,
                           int waitingThreads,
                           String status) {
}
