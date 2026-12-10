import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates JDBC query timeouts using Statement.setQueryTimeout().
 *
 * Query timeout is expressed in seconds. If the driver determines that
 * execution exceeds the configured limit, it raises SQLException.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Start MySQL and create the college_db database.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Note: Driver support and timeout behavior can vary. A timeout is not
 * guaranteed to stop every server-side operation immediately.
 */
public class JDBCQueryTimeoutDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final int QUERY_TIMEOUT_SECONDS = 3;

    public static void main(String[] args) {
        System.out.println("JDBC query timeout demonstration");
        System.out.println("Configured query timeout: "
                + QUERY_TIMEOUT_SECONDS + " seconds");

        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
             Statement statement = connection.createStatement()) {

            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            System.out.println("Executing a database query...");

            // MySQL supports SLEEP(). This query is intended to exceed the
            // configured timeout so that timeout handling can be observed.
            long startNanos = System.nanoTime();

            try {
                boolean hasResultSet = statement.execute("SELECT SLEEP(10)");
                long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

                System.out.println("Query completed. Result set returned: "
                        + hasResultSet);
                System.out.println("Elapsed time: " + elapsedMs + " ms");
                System.out.println("The driver/database may not have enforced "
                        + "the requested timeout as expected.");

            } catch (SQLException e) {
                long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

                System.err.println("Query execution raised an SQLException.");
                System.err.println("Message: " + e.getMessage());
                System.err.println("SQLState: " + e.getSQLState());
                System.err.println("Vendor error code: " + e.getErrorCode());
                System.err.println("Elapsed time: " + elapsedMs + " ms");

                if (isCancellationOrTimeout(e)) {
                    System.out.println("The error appears related to query cancellation "
                            + "or timeout.");
                } else {
                    System.out.println("The error may have another database or "
                            + "connectivity cause.");
                }
            }

        } catch (SQLException e) {
            System.err.println("Could not connect to the database: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
        }
    }

    private static boolean isCancellationOrTimeout(SQLException exception) {
        for (SQLException current = exception; current != null;
             current = current.getNextException()) {
            String state = current.getSQLState();
            String message = current.getMessage();

            if ((state != null && state.startsWith("HYT"))
                    || (message != null
                    && (message.toLowerCase().contains("timeout")
                    || message.toLowerCase().contains("cancel")))) {
                return true;
            }
        }

        return false;
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Change QUERY_TIMEOUT_SECONDS to 15 and run again.
 * 2. Replace SELECT SLEEP(10) with SELECT 1.
 * 3. Compare query execution time with the configured timeout.
 *
 * Important distinctions:
 * - Connection timeout: time allowed to obtain a database connection.
 * - Query timeout: JDBC statement execution limit.
 * - Socket timeout: network read timeout configured by the JDBC driver.
 *
 * These settings solve different problems and should be configured separately.
 */
