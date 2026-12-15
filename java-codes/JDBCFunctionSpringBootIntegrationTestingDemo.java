/*
 * Program 194: JDBC Function Spring Boot Integration Testing Demo
 *
 * Maven dependencies:
 *
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.postgresql:postgresql (runtime)
 *   org.springframework.boot:spring-boot-starter-test (test)
 *   org.testcontainers:junit-jupiter (test)
 *   org.testcontainers:postgresql (test)
 *
 * Use Spring Boot 3.x, Java 17+, and a Testcontainers-compatible Docker runtime.
 *
 * This source file contains the application and illustrative test classes.
 * In a Maven project, put the application in src/main/java and the test classes
 * in src/test/java. The test classes should be separate files matching their
 * public class names.
 *
 * Run tests:
 *   mvn test
 *
 * The Testcontainers test starts a disposable PostgreSQL container, creates
 * the database function, and tests the real JDBC integration. No local
 * PostgreSQL server or manually configured test database is required.
 */

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// ============================ APPLICATION ============================

@SpringBootApplication
public class JDBCFunctionSpringBootIntegrationTestingDemo {

    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootIntegrationTestingDemo.class, args);
    }
}

@Service
class TestedCalculationService {

    private final JdbcTemplate jdbcTemplate;

    TestedCalculationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public int calculate(int input) {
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
@RequestMapping("/api/test-calculations")
class TestedCalculationController {

    private final TestedCalculationService service;

    TestedCalculationController(TestedCalculationService service) {
        this.service = service;
    }

    @GetMapping("/{input}")
    public CalculationTestResponse calculate(@PathVariable int input) {
        return new CalculationTestResponse(input, service.calculate(input));
    }
}

record CalculationTestResponse(int input, int result) {
}

// ======================== SERVICE UNIT TEST ===========================
/*
 * Suggested file: src/test/java/CalculationServiceUnitTest.java
 *
 * This unit test isolates the service using Mockito. It does not require
 * PostgreSQL or Docker.
 *
 * Imports for the test:
 *
 *   import org.junit.jupiter.api.Test;
 *   import org.junit.jupiter.api.extension.ExtendWith;
 *   import org.mockito.InjectMocks;
 *   import org.mockito.Mock;
 *   import org.mockito.junit.jupiter.MockitoExtension;
 *   import org.springframework.jdbc.core.JdbcTemplate;
 *   import static org.junit.jupiter.api.Assertions.*;
 *   import static org.mockito.Mockito.*;
 *
 * @ExtendWith(MockitoExtension.class)
 * class CalculationServiceUnitTest {
 *
 *     @Mock JdbcTemplate jdbcTemplate;
 *     @InjectMocks TestedCalculationService service;
 *
 *     @Test
 *     void returnsDatabaseFunctionResult() {
 *         when(jdbcTemplate.queryForObject(
 *             "SELECT calculate_value(?)", Integer.class, 12))
 *             .thenReturn(120);
 *
 *         assertEquals(120, service.calculate(12));
 *     }
 *
 *     @Test
 *     void throwsWhenDatabaseReturnsNull() {
 *         when(jdbcTemplate.queryForObject(
 *             "SELECT calculate_value(?)", Integer.class, 12))
 *             .thenReturn(null);
 *
 *         assertThrows(IllegalStateException.class,
 *             () -> service.calculate(12));
 *     }
 * }
 */

// ======================= POSTGRES INTEGRATION TEST ====================
/*
 * Suggested file: src/test/java/CalculationPostgresIntegrationTest.java
 *
 * Testcontainers launches a real PostgreSQL instance and Spring Boot connects
 * to it using the container's dynamically assigned JDBC URL.
 *
 * Imports for the test:
 *
 *   import org.junit.jupiter.api.BeforeEach;
 *   import org.junit.jupiter.api.Test;
 *   import org.springframework.beans.factory.annotation.Autowired;
 *   import org.springframework.boot.test.context.SpringBootTest;
 *   import org.springframework.jdbc.core.JdbcTemplate;
 *   import org.springframework.test.context.DynamicPropertyRegistry;
 *   import org.springframework.test.context.DynamicPropertySource;
 *   import org.testcontainers.containers.PostgreSQLContainer;
 *   import org.testcontainers.junit.jupiter.Container;
 *   import org.testcontainers.junit.jupiter.Testcontainers;
 *   import static org.junit.jupiter.api.Assertions.*;
 *
 * @SpringBootTest
 * @Testcontainers
 * class CalculationPostgresIntegrationTest {
 *
 *     @Container
 *     static final PostgreSQLContainer<?> POSTGRES =
 *         new PostgreSQLContainer<>("postgres:16-alpine")
 *             .withDatabaseName("testdb")
 *             .withUsername("testuser")
 *             .withPassword("testpass");
 *
 *     @DynamicPropertySource
 *     static void configureDatabase(DynamicPropertyRegistry registry) {
 *         registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
 *         registry.add("spring.datasource.username", POSTGRES::getUsername);
 *         registry.add("spring.datasource.password", POSTGRES::getPassword);
 *     }
 *
 *     @Autowired JdbcTemplate jdbcTemplate;
 *     @Autowired TestedCalculationService service;
 *
 *     @BeforeEach
 *     void createFunction() {
 *         jdbcTemplate.execute(
 *             "CREATE OR REPLACE FUNCTION calculate_value(input_value INTEGER) " +
 *             "RETURNS INTEGER LANGUAGE SQL IMMUTABLE " +
 *             "AS $$ SELECT input_value * 10; $$"
 *         );
 *     }
 *
 *     @Test
 *     void callsRealPostgresFunctionThroughJdbc() {
 *         assertEquals(120, service.calculate(12));
 *     }
 * }
 *
 * =========================== TESTING NOTES ===========================
 *
 * 1. Unit tests verify Java service behavior with mocked dependencies.
 * 2. Integration tests verify the actual PostgreSQL function and JDBC wiring.
 * 3. Testcontainers uses an isolated disposable database for repeatability.
 * 4. Keep test code in src/test/java, not in the production source folder.
 * 5. For CI, configure the runner with Docker/Testcontainers support.
 */
