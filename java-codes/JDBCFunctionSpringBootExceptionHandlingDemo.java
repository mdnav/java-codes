/*
 * Program 191: JDBC Function Spring Boot Exception Handling Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-validation
 *   org.postgresql:postgresql (runtime)
 *
 * Use Spring Boot 3.x with Java 17 or later.
 *
 * PostgreSQL setup:
 *
 *   CREATE OR REPLACE FUNCTION calculate_value(input_value INTEGER)
 *   RETURNS INTEGER
 *   LANGUAGE plpgsql
 *   IMMUTABLE
 *   AS $$
 *   BEGIN
 *       IF input_value < 0 THEN
 *           RAISE EXCEPTION 'Input must not be negative'
 *               USING ERRCODE = '22023';
 *       END IF;
 *       RETURN input_value * 10;
 *   END;
 *   $$;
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
 * Try:
 *   GET http://localhost:8080/api/calculate/12
 *   GET http://localhost:8080/api/calculate/-2
 *
 * Demonstrates:
 *   - Request validation and custom application exceptions.
 *   - Translating Spring JDBC DataAccessException into a domain exception.
 *   - Centralized REST error responses with @RestControllerAdvice.
 *   - Avoiding disclosure of database credentials, SQL, or stack traces.
 *
 * Production note:
 * Log diagnostic details on the server with an appropriate logging framework.
 * Return safe, stable error messages to clients.
 */

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.annotation.ResponseStatus;

@SpringBootApplication
public class JDBCFunctionSpringBootExceptionHandlingDemo {

    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootExceptionHandlingDemo.class, args);
    }
}

@Service
class CalculationService {

    private final JdbcTemplate jdbcTemplate;

    CalculationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public int calculate(int input) {
        if (input < 0) {
            throw new InvalidCalculationInputException(
                    "Input must be zero or greater.");
        }

        try {
            Integer result = jdbcTemplate.queryForObject(
                    "SELECT calculate_value(?)",
                    Integer.class,
                    input
            );

            if (result == null) {
                throw new CalculationFailedException(
                        "The database function returned no result.");
            }

            return result;
        } catch (DataAccessException exception) {
            // Preserve the cause for server-side diagnostics, but do not expose
            // database internals in the HTTP response.
            throw new CalculationFailedException(
                    "The calculation could not be completed.", exception);
        }
    }
}

@RestController
@RequestMapping("/api/calculate")
class CalculationController {

    private final CalculationService calculationService;

    CalculationController(CalculationService calculationService) {
        this.calculationService = calculationService;
    }

    @GetMapping("/{input}")
    public CalculationResponse calculate(@PathVariable int input) {
        return new CalculationResponse(input, calculationService.calculate(input));
    }
}

@RestControllerAdvice
class GlobalApiExceptionHandler {

    @ExceptionHandler(InvalidCalculationInputException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidInput(
            InvalidCalculationInputException exception) {
        return ResponseEntity.badRequest().body(
                new ApiErrorResponse("INVALID_INPUT", exception.getMessage()));
    }

    @ExceptionHandler(CalculationFailedException.class)
    public ResponseEntity<ApiErrorResponse> handleCalculationFailure(
            CalculationFailedException exception) {
        // In a real application, log exception.getCause() using SLF4J.
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(
                new ApiErrorResponse("CALCULATION_FAILED", exception.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(Exception exception) {
        // Do not return exception details or stack traces to the client.
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(
                new ApiErrorResponse("INTERNAL_ERROR",
                        "An unexpected error occurred."));
    }
}

class InvalidCalculationInputException extends RuntimeException {
    InvalidCalculationInputException(String message) {
        super(message);
    }
}

class CalculationFailedException extends RuntimeException {
    CalculationFailedException(String message) {
        super(message);
    }

    CalculationFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}

record CalculationResponse(int input, int result) {
}

record ApiErrorResponse(String code, String message) {
}
