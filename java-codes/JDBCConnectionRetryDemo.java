import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * Demonstrates retrying a JDBC connection after temporary connection failures.
 *
 * Prerequisites:
 * 1. Add the MySQL Connector/J driver to the project classpath.
 * 2. Start MySQL and create the college_db database.
 * 3. Set DB_URL, DB_USER, and DB_PASSWORD to match your environment.
 *
 * Example URL options:
 * connectTimeout=5000 limits the time spent establishing a connection.
 * socketTimeout=10000 limits socket read operations.
 */
public class JDBCConnectionRetryDemo {

    private static final String DB_URL = System.getenv().getOrDefault(
            "DB_URL",
            "jdbc:mysql://localhost:3306/college_db?connectTimeout=5000&socketTimeout=10000"
    );
    private static final String DB_USER = System.getenv().getOrDefault("DB_USER", "root");
    private static final String DB_PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "your_password");

    private static final int MAX_ATTEMPTS = 5;
    private static final long INITIAL_DELAY_MS = 1_000;
    private static final long MAX_DELAY_MS = 8_000;

    public static void main(String[] args) {
        try (Connection connection = connectWithRetry()) {
            if (connection == null) {
                System.out.println("A database connection could not be established.");
                return;
            }

            System.out.println("Database connection established successfully.");
            System.out.println("Database: " + connection.getMetaData().getDatabaseProductName());
            System.out.println("Version: " + connection.getMetaData().getDatabaseProductVersion());
        } catch (SQLException e) {
            System.err.println("Connection failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    /**
     * Attempts to connect repeatedly when the failure appears transient.
     * Non-connection errors, such as invalid credentials, are not retried.
     */
    private static Connection connectWithRetry() throws SQLException {
        long delayMs = INITIAL_DELAY_MS;

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                System.out.println("Connection attempt " + attempt + " of " + MAX_ATTEMPTS + "...");
                Connection connection = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);

                if (connection.isValid(3)) {
                    return connection;
                }

                connection.close();
                throw new SQLException("The driver returned a connection that failed validation.", "08006");
            } catch (SQLException e) {
                boolean finalAttempt = attempt == MAX_ATTEMPTS;

                System.err.println("Attempt " + attempt + " failed: " + e.getMessage());

                if (finalAttempt || !isTransientConnectionError(e)) {
                    throw e;
                }

                System.out.println("Temporary connection failure. Retrying in " + delayMs + " ms...");

                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException(
                            "Connection retry interrupted; stopping retry attempts.",
                            interrupted
                    );
                }

                delayMs = Math.min(delayMs * 2, MAX_DELAY_MS);
            }
        }

        return null; // The loop normally returns a connection or throws an exception.
    }

    /**
     * SQLState class 08 represents connection exceptions.
     * Authentication and configuration errors generally use other SQLState classes.
     */
    private static boolean isTransientConnectionError(SQLException exception) {
        for (SQLException current = exception; current != null; current = current.getNextException()) {
            String sqlState = current.getSQLState();

            if (sqlState != null && sqlState.startsWith("08")) {
                return true;
            }
        }

        return false;
    }
}
