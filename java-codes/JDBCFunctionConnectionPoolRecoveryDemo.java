/*
 * Program 182: JDBC Function Connection Pool Recovery Demo
 *
 * Dependencies (Maven):
 *   com.zaxxer:HikariCP
 *   org.postgresql:postgresql
 *
 * Environment variables:
 *   DB_URL      (example: jdbc:postgresql://localhost:5432/mydatabase)
 *   DB_USER
 *   DB_PASSWORD
 *
 * PostgreSQL function:
 *   CREATE OR REPLACE FUNCTION calculate_value(input_value INTEGER)
 *   RETURNS INTEGER
 *   LANGUAGE SQL
 *   IMMUTABLE
 *   AS $$ SELECT input_value * 10; $$;
 *
 * Demonstrates how an application can handle temporary database failures:
 *   1. Configure connection validation and timeouts.
 *   2. Execute a database function with bounded retries.
 *   3. Close a broken connection instead of returning it to the pool.
 *   4. Retry transient SQL failures with a short backoff.
 *
 * Important:
 * HikariCP manages connection lifecycle and replaces connections that it
 * identifies as broken. This demo does not forcibly disconnect PostgreSQL.
 * A retry is safe here because calculate_value is a read-only function.
 * Do not blindly retry non-idempotent operations such as payments or inserts.
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.concurrent.TimeUnit;

public class JDBCFunctionConnectionPoolRecoveryDemo {

    private static final int MAX_ATTEMPTS = 3;
    private static final long INITIAL_BACKOFF_MS = 1000;

    public static void main(String[] args) {
        String jdbcUrl = System.getenv("DB_URL");
        String username = System.getenv("DB_USER");
        String password = System.getenv("DB_PASSWORD");

        if (isBlank(jdbcUrl) || isBlank(username) || password == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD before running.");
            return;
        }

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setPoolName("RecoveryDemoPool");
        config.setMaximumPoolSize(3);
        config.setConnectionTimeout(5000);
        config.setValidationTimeout(3000);
        config.setMaxLifetime(TimeUnit.MINUTES.toMillis(30));
        config.setKeepaliveTime(TimeUnit.MINUTES.toMillis(2));

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            System.out.println("Connection pool initialized.");

            // This first call establishes the normal successful path.
            executeWithRetry(dataSource, 12);

            System.out.println("\nRecovery guidance:");
            System.out.println("- If the database is temporarily unavailable, a connection attempt may fail.");
            System.out.println("- HikariCP validates and retires connections it recognizes as broken.");
            System.out.println("- The application retries only a bounded number of times.");
            System.out.println("- If the database remains unavailable, the operation fails visibly.");
            System.out.println("\nTo observe recovery, temporarily stop/restart the database");
            System.out.println("while running a test workload, then invoke the operation again.");
        } catch (SQLException e) {
            System.err.println("Pool initialization or shutdown failed: " + e.getMessage());
        }
    }

    private static void executeWithRetry(HikariDataSource dataSource, int inputValue)
            throws SQLException {
        SQLException lastFailure = null;

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                int result = callFunction(dataSource, inputValue);
                System.out.println("Attempt " + attempt + " succeeded. Result: " + result);
                return;
            } catch (SQLException e) {
                lastFailure = e;
                System.err.println("Attempt " + attempt + " failed: " + e.getMessage());

                if (!isRetryable(e) || attempt == MAX_ATTEMPTS) {
                    break;
                }

                long backoff = INITIAL_BACKOFF_MS * attempt;
                System.out.println("Waiting " + backoff + " ms before retrying...");
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    SQLException interruptedFailure =
                            new SQLException("Retry wait was interrupted.", interrupted);
                    interruptedFailure.addSuppressed(e);
                    throw interruptedFailure;
                }
            }
        }

        throw new SQLException("Database operation failed after "
                + MAX_ATTEMPTS + " attempt(s).", lastFailure);
    }

    private static int callFunction(HikariDataSource dataSource, int inputValue)
            throws SQLException {
        // try-with-resources closes the connection even when execution fails.
        // HikariCP can then decide whether the connection is reusable.
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement =
                     connection.prepareStatement("SELECT calculate_value(?)")) {

            statement.setInt(1, inputValue);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("The database function returned no row.");
                }
                return resultSet.getInt(1);
            }
        }
    }

    private static boolean isRetryable(SQLException exception) {
        for (SQLException current = exception;
             current != null;
             current = current.getNextException()) {

            if (current instanceof SQLTransientConnectionException) {
                return true;
            }

            String sqlState = current.getSQLState();

            // SQLState class 08 indicates connection exceptions.
            // Class 40 indicates transaction rollback; this demo's read-only
            // function can be retried, but writes require operation-specific care.
            if (sqlState != null
                    && (sqlState.startsWith("08") || sqlState.startsWith("40"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
