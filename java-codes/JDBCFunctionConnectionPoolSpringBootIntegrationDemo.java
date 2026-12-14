/*
 * Program 189: JDBC Function Connection Pool Spring Boot Integration Demo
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
 *   RETURNS INTEGER LANGUAGE SQL IMMUTABLE
 *   AS $$ SELECT input_value * 10; $$;
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.datasource.hikari.maximum-pool-size=10
 *   spring.datasource.hikari.minimum-idle=2
 *   spring.datasource.hikari.connection-timeout=30000
 *
 * Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Run: mvn spring-boot:run
 * Test: GET http://localhost:8080/api/function/12
 *
 * Spring Boot auto-configures a HikariCP DataSource and JdbcTemplate.
 * Constructor injection supplies dependencies; do not create a pool per request.
 */

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
public class JDBCFunctionConnectionPoolSpringBootIntegrationDemo {

    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionConnectionPoolSpringBootIntegrationDemo.class, args);
    }
}

@Service
class DatabaseFunctionService {

    private final JdbcTemplate jdbcTemplate;

    DatabaseFunctionService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public int calculateValue(int input) {
        Integer result = jdbcTemplate.queryForObject(
                "SELECT calculate_value(?)",
                Integer.class,
                input
        );

        if (result == null) {
            throw new IllegalStateException("Database function returned NULL.");
        }

        return result;
    }
}

@RestController
class DatabaseFunctionController {

    private final DatabaseFunctionService functionService;

    DatabaseFunctionController(DatabaseFunctionService functionService) {
        this.functionService = functionService;
    }

    @GetMapping("/api/function/{input}")
    public FunctionResponse calculate(@PathVariable int input) {
        return new FunctionResponse(input, functionService.calculateValue(input));
    }
}

record FunctionResponse(int input, int result) {
}
