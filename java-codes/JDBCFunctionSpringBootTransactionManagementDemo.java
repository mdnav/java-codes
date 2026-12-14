/*
 * Program 190: JDBC Function Spring Boot Transaction Management Demo
 *
 * Maven dependencies:
 *   org.springframework.boot:spring-boot-starter-web
 *   org.springframework.boot:spring-boot-starter-jdbc
 *   org.postgresql:postgresql (runtime)
 *
 * Use Spring Boot 3.x with Java 17 or later.
 *
 * PostgreSQL setup:
 *
 *   CREATE TABLE account_balance (
 *       account_id BIGINT PRIMARY KEY,
 *       balance NUMERIC(12, 2) NOT NULL CHECK (balance >= 0)
 *   );
 *
 *   INSERT INTO account_balance(account_id, balance)
 *   VALUES (1, 1000.00), (2, 500.00)
 *   ON CONFLICT (account_id) DO NOTHING;
 *
 *   CREATE OR REPLACE FUNCTION transfer_amount(
 *       source_id BIGINT,
 *       destination_id BIGINT,
 *       transfer_amount NUMERIC
 *   )
 *   RETURNS VOID
 *   LANGUAGE plpgsql
 *   AS $$
 *   BEGIN
 *       IF transfer_amount <= 0 THEN
 *           RAISE EXCEPTION 'Transfer amount must be positive';
 *       END IF;
 *
 *       UPDATE account_balance
 *       SET balance = balance - transfer_amount
 *       WHERE account_id = source_id
 *         AND balance >= transfer_amount;
 *
 *       IF NOT FOUND THEN
 *           RAISE EXCEPTION 'Source account missing or insufficient funds';
 *       END IF;
 *
 *       UPDATE account_balance
 *       SET balance = balance + transfer_amount
 *       WHERE account_id = destination_id;
 *
 *       IF NOT FOUND THEN
 *           RAISE EXCEPTION 'Destination account does not exist';
 *       END IF;
 *   END;
 *   $$;
 *
 * application.properties:
 *   spring.datasource.url=${DB_URL}
 *   spring.datasource.username=${DB_USER}
 *   spring.datasource.password=${DB_PASSWORD}
 *   spring.datasource.hikari.maximum-pool-size=10
 *
 * Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Run: mvn spring-boot:run
 *
 * Test:
 *   POST http://localhost:8080/api/transfers?sourceId=1&destinationId=2&amount=100
 *
 * Demonstrates:
 *   - Spring-managed transaction boundaries using @Transactional.
 *   - Calling a PostgreSQL function inside a transaction.
 *   - Commit on success and rollback when a runtime exception occurs.
 *   - Reading account balances after the operation.
 *
 * Important:
 * The service method is public and called through a Spring-managed bean proxy.
 * Keep the transactional method in a separate bean from its caller; direct
 * self-invocation does not pass through Spring's transaction proxy.
 */

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.math.BigDecimal;

@SpringBootApplication
public class JDBCFunctionSpringBootTransactionManagementDemo {

    public static void main(String[] args) {
        SpringApplication.run(
                JDBCFunctionSpringBootTransactionManagementDemo.class, args);
    }
}

@Service
class AccountTransferService {

    private final JdbcTemplate jdbcTemplate;

    AccountTransferService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public TransferResult transfer(long sourceId,
                                  long destinationId,
                                  BigDecimal amount) {
        if (sourceId == destinationId) {
            throw new IllegalArgumentException("Source and destination must differ.");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero.");
        }

        // PostgreSQL function errors propagate as DataAccessException.
        // Spring rolls back this transaction when the unchecked exception escapes.
        jdbcTemplate.query(
                "SELECT transfer_amount(?, ?, ?)",
                resultSet -> null,
                sourceId,
                destinationId,
                amount
        );

        BigDecimal sourceBalance = getBalance(sourceId);
        BigDecimal destinationBalance = getBalance(destinationId);

        return new TransferResult(sourceId, destinationId, amount,
                sourceBalance, destinationBalance, "COMMITTED");
    }

    public BigDecimal getBalance(long accountId) {
        return jdbcTemplate.queryForObject(
                "SELECT balance FROM account_balance WHERE account_id = ?",
                BigDecimal.class,
                accountId
        );
    }
}

@RestController
@RequestMapping("/api/transfers")
class AccountTransferController {

    private final AccountTransferService transferService;

    AccountTransferController(AccountTransferService transferService) {
        this.transferService = transferService;
    }

    @PostMapping
    public TransferResult transfer(
            @RequestParam long sourceId,
            @RequestParam long destinationId,
            @RequestParam BigDecimal amount) {
        return transferService.transfer(sourceId, destinationId, amount);
    }
}

record TransferResult(long sourceId,
                      long destinationId,
                      BigDecimal amount,
                      BigDecimal sourceBalance,
                      BigDecimal destinationBalance,
                      String status) {
}

@RestControllerAdvice
class TransferExceptionHandler {

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ErrorResponse handleInvalidRequest(IllegalArgumentException exception) {
        return new ErrorResponse(exception.getMessage());
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ErrorResponse handleTransferFailure(Exception exception) {
        return new ErrorResponse("Transfer failed; transaction was rolled back. "
                + exception.getMessage());
    }
}

record ErrorResponse(String message) {
}
