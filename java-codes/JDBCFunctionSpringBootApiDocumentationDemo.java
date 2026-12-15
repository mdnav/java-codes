/*
 * Program 195: JDBC Function Spring Boot API Documentation Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.postgresql:postgresql (runtime)
 *   org.springdoc:springdoc-openapi-starter-webmvc-ui:2.8.5
 *
 * Use Spring Boot 3.x with Java 17 or later. Choose a springdoc 2.x release
 * compatible with the Spring Boot version used by your project.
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
 *   springdoc.api-docs.path=/api-docs
 *   springdoc.swagger-ui.path=/swagger-ui.html
 *
 * Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Run: mvn spring-boot:run
 *
 * Open:
 *   http://localhost:8080/swagger-ui.html
 *   http://localhost:8080/api-docs
 *
 * Demonstrates OpenAPI metadata, endpoint documentation, request constraints,
 * response schemas, and common HTTP error responses.
 */

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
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

@SpringBootApplication
public class JDBCFunctionSpringBootApiDocumentationDemo {

    public static void main(String[] args) {
        SpringApplication.run(JDBCFunctionSpringBootApiDocumentationDemo.class, args);
    }
}

@Service
class DocumentedCalculationService {

    private final JdbcTemplate jdbcTemplate;

    DocumentedCalculationService(JdbcTemplate jdbcTemplate) {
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
@RequestMapping("/api/documented-calculations")
@Tag(name = "Database Calculations",
     description = "Endpoints that execute PostgreSQL calculation functions")
class DocumentedCalculationController {

    private final DocumentedCalculationService service;

    DocumentedCalculationController(DocumentedCalculationService service) {
        this.service = service;
    }

    @GetMapping("/{input}")
    @Operation(
            summary = "Calculate a value",
            description = "Calls the PostgreSQL calculate_value(input) function. "
                    + "The function multiplies the supplied integer by 10."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "200",
                    description = "Calculation completed",
                    content = @Content(schema = @Schema(
                            implementation = CalculationApiResponse.class))),
            @ApiResponse(responseCode = "400",
                    description = "Input is outside the permitted range",
                    content = @Content(schema = @Schema(
                            implementation = ApiError.class))),
            @ApiResponse(responseCode = "500",
                    description = "Database operation failed",
                    content = @Content(schema = @Schema(
                            implementation = ApiError.class)))
    })
    public CalculationApiResponse calculate(
            @Parameter(description = "Integer from 0 through 1000000",
                    example = "12")
            @PathVariable
            @Min(0) @Max(1_000_000) int input) {
        if (input < 0 || input > 1_000_000) {
            throw new IllegalArgumentException(
                    "Input must be between 0 and 1000000.");
        }

        return new CalculationApiResponse(
                input, service.calculate(input), "SUCCESS");
    }
}

@RestControllerAdvice
class DocumentedApiExceptionHandler {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> handleBadRequest(
            IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(
                new ApiError("INVALID_INPUT", exception.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleUnexpected(Exception exception) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(
                new ApiError("INTERNAL_ERROR",
                        "The calculation could not be completed."));
    }
}

@Schema(description = "Successful calculation response")
record CalculationApiResponse(
        @Schema(example = "12") int input,
        @Schema(example = "120") int result,
        @Schema(example = "SUCCESS") String status) {
}

@Schema(description = "API error response")
record ApiError(
        @Schema(example = "INVALID_INPUT") String code,
        @Schema(example = "Input must be between 0 and 1000000.")
        String message) {
}

/*
 * Notes:
 * - Springdoc discovers controller mappings and OpenAPI annotations at runtime.
 * - Swagger UI provides an interactive interface for trying documented routes.
 * - Add @Validated to the controller (or use a validated request DTO) when
 *   relying on method-parameter Bean Validation; the explicit range check
 *   above ensures this example enforces its business rule regardless.
 * - Do not expose Swagger UI or detailed operational endpoints publicly in
 *   production unless access is appropriately controlled.
 */
