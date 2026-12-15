/*
 * Program 192: JDBC Function Spring Boot Request Validation Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.springframework.boot:spring-boot-starter-validation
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
 *
 * Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Run: mvn spring-boot:run
 *
 * Example request:
 *   POST http://localhost:8080/api/calculations
 *   Content-Type: application/json
 *   {"input": 12}
 *
 * Validation examples:
 *   {"input": -5}       -> rejected by @Min
 *   {"input": 1000001}  -> rejected by @Max
 *   {"input": null}     -> rejected by @NotNull
 *   {}                  -> rejected by @NotNull
 *
 * Demonstrates Jakarta Bean Validation on a request DTO, method-level
 * validation for a service business rule, and consistent validation errors.
 */

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

@SpringBootApplication
public class JDBCFunctionSpringBootRequestValidationDemo {

    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootRequestValidationDemo.class, args);
    }
}

record CalculationRequest(
        @NotNull(message = "Input is required")
        @Min(value = 0, message = "Input must be at least 0")
        @Max(value = 1_000_000, message = "Input must not exceed 1000000")
        Integer input) {
}

record CalculationResponse(Integer input, Integer result, String status) {
}

record ValidationErrorResponse(String code, String message,
                               Map<String, String> fieldErrors) {
}

@Service
class ValidatedCalculationService {

    private final JdbcTemplate jdbcTemplate;

    ValidatedCalculationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public int calculate(int input) {
        // Keep important business constraints in the service as well;
        // clients can bypass HTTP validation by calling other entry points.
        if (input < 0 || input > 1_000_000) {
            throw new IllegalArgumentException("Input is outside the allowed range.");
        }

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
@RequestMapping("/api/calculations")
class ValidatedCalculationController {

    private final ValidatedCalculationService calculationService;

    ValidatedCalculationController(ValidatedCalculationService calculationService) {
        this.calculationService = calculationService;
    }

    @PostMapping
    public CalculationResponse calculate(
            @Valid @RequestBody CalculationRequest request) {
        int result = calculationService.calculate(request.input());
        return new CalculationResponse(request.input(), result, "SUCCESS");
    }
}

@RestControllerAdvice
class RequestValidationExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ValidationErrorResponse> handleValidation(
            MethodArgumentNotValidException exception) {
        Map<String, String> errors = new LinkedHashMap<>();

        for (FieldError fieldError :
                exception.getBindingResult().getFieldErrors()) {
            errors.putIfAbsent(fieldError.getField(), fieldError.getDefaultMessage());
        }

        ValidationErrorResponse body = new ValidationErrorResponse(
                "VALIDATION_FAILED",
                "One or more request fields are invalid.",
                errors
        );
        return ResponseEntity.badRequest().body(body);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ValidationErrorResponse> handleBusinessRule(
            IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(
                new ValidationErrorResponse(
                        "BUSINESS_RULE_VIOLATION",
                        exception.getMessage(),
                        Map.of()
                )
        );
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ValidationErrorResponse> handleUnexpected(
            Exception exception) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(
                new ValidationErrorResponse(
                        "INTERNAL_ERROR",
                        "An unexpected error occurred.",
                        Map.of()
                )
        );
    }
}
