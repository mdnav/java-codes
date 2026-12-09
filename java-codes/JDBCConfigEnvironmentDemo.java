import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Demonstrates loading JDBC configuration from environment variables
 * and Java system properties instead of hardcoding credentials.
 *
 * Environment variables:
 *   DB_URL, DB_USER, DB_PASSWORD
 *
 * Optional JVM system properties (take precedence over environment variables):
 *   -Ddb.url=...
 *   -Ddb.user=...
 *   -Ddb.password=...
 *
 * Example:
 *   java -Ddb.url=jdbc:mysql://localhost:3306/college_db \
 *        -Ddb.user=root -Ddb.password=secret JDBCConfigEnvironmentDemo
 *
 * Add MySQL Connector/J to the project's classpath before running.
 */
public class JDBCConfigEnvironmentDemo {

    private static final String DEFAULT_URL =
            "jdbc:mysql://localhost:3306/college_db?connectTimeout=5000&socketTimeout=10000";

    public static void main(String[] args) {
        try {
            DatabaseConfig config = loadConfiguration();

            System.out.println("JDBC configuration loaded.");
            System.out.println("JDBC URL: " + config.url);
            System.out.println("Username configured: " + !config.username.isBlank());
            System.out.println("Password configured: " + !config.password.isBlank());

            // Never print the password or include it in diagnostic messages.
            try (Connection connection = DriverManager.getConnection(
                    config.url, config.username, config.password)) {

                System.out.println("Database connection successful.");
                System.out.println("Database: "
                        + connection.getMetaData().getDatabaseProductName());
                System.out.println("Version: "
                        + connection.getMetaData().getDatabaseProductVersion());
            }
        } catch (IllegalStateException e) {
            System.err.println("Configuration error: " + e.getMessage());
        } catch (SQLException e) {
            System.err.println("Database connection failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static DatabaseConfig loadConfiguration() {
        String url = getSetting("db.url", "DB_URL", DEFAULT_URL);
        String username = getSetting("db.user", "DB_USER", "");
        String password = getSetting("db.password", "DB_PASSWORD", "");

        if (username.isBlank()) {
            throw new IllegalStateException(
                    "Set DB_USER or pass the -Ddb.user system property."
            );
        }

        if (password.isBlank()) {
            throw new IllegalStateException(
                    "Set DB_PASSWORD or pass the -Ddb.password system property."
            );
        }

        if (url.isBlank()) {
            throw new IllegalStateException(
                    "Set DB_URL or pass the -Ddb.url system property."
            );
        }

        return new DatabaseConfig(url, username, password);
    }

    /**
     * System property has priority, then environment variable, then fallback.
     */
    private static String getSetting(
            String propertyName,
            String environmentName,
            String defaultValue) {

        String propertyValue = System.getProperty(propertyName);
        if (propertyValue != null && !propertyValue.isBlank()) {
            return propertyValue.trim();
        }

        String environmentValue = System.getenv(environmentName);
        if (environmentValue != null && !environmentValue.isBlank()) {
            return environmentValue.trim();
        }

        return defaultValue;
    }

    private static class DatabaseConfig {
        private final String url;
        private final String username;
        private final String password;

        private DatabaseConfig(String url, String username, String password) {
            this.url = url;
            this.username = username;
            this.password = password;
        }
    }
}
