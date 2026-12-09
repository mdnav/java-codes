import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Demonstrates configurable HikariCP settings for a JDBC application.
 *
 * Topics:
 * - Maximum pool size and minimum idle connections
 * - Connection, idle, and maximum lifetime timeouts
 * - Validation and leak-detection settings
 * - Externalized configuration through environment variables
 *
 * Prerequisites:
 * 1. Add HikariCP and MySQL Connector/J dependencies.
 * 2. Start MySQL and create the college_db database.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD.
 *
 * Optional environment variables:
 *   DB_POOL_NAME
 *   DB_POOL_MAX_SIZE
 *   DB_POOL_MIN_IDLE
 *   DB_POOL_CONNECTION_TIMEOUT_MS
 *   DB_POOL_IDLE_TIMEOUT_MS
 *   DB_POOL_MAX_LIFETIME_MS
 *   DB_POOL_LEAK_DETECTION_MS
 */
public class JDBCConnectionPoolConfigurationDemo {

    public static void main(String[] args) {
        HikariConfig config = buildConfiguration();

        // The data source owns the pool. Closing it shuts the pool down.
        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            System.out.println("HikariCP pool started.");
            System.out.println("Pool name: " + dataSource.getPoolName());
            System.out.println("Maximum pool size: " + dataSource.getMaximumPoolSize());
            System.out.println("Minimum idle connections: " + dataSource.getMinimumIdle());
            System.out.println("Connection timeout: "
                    + dataSource.getConnectionTimeout() + " ms");
            System.out.println("Idle timeout: " + dataSource.getIdleTimeout() + " ms");
            System.out.println("Maximum lifetime: "
                    + dataSource.getMaxLifetime() + " ms");
            System.out.println("Leak detection threshold: "
                    + dataSource.getLeakDetectionThreshold() + " ms");

            // Borrow and return a connection to verify that the pool can serve requests.
            try (Connection connection = dataSource.getConnection()) {
                System.out.println("Connection acquired: " + connection.isValid(3));
                System.out.println("Database: "
                        + connection.getMetaData().getDatabaseProductName());
            }

            System.out.println("Connection returned to the pool.");
        } catch (SQLException e) {
            System.err.println("Database connection failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
        } catch (IllegalArgumentException e) {
            System.err.println("Invalid pool configuration: " + e.getMessage());
        }

        System.out.println("Pool closed.");
    }

    private static HikariConfig buildConfiguration() {
        HikariConfig config = new HikariConfig();

        config.setJdbcUrl(setting(
                "DB_URL", "jdbc:mysql://localhost:3306/college_db"
        ));
        config.setUsername(setting("DB_USER", "root"));
        config.setPassword(setting("DB_PASSWORD", ""));
        config.setPoolName(setting("DB_POOL_NAME", "CollegeApplicationPool"));

        int maximumPoolSize = positiveInt("DB_POOL_MAX_SIZE", 10);
        int minimumIdle = nonNegativeInt("DB_POOL_MIN_IDLE", 2);

        if (minimumIdle > maximumPoolSize) {
            throw new IllegalArgumentException(
                    "DB_POOL_MIN_IDLE cannot exceed DB_POOL_MAX_SIZE."
            );
        }

        config.setMaximumPoolSize(maximumPoolSize);
        config.setMinimumIdle(minimumIdle);

        // Timeouts are in milliseconds.
        config.setConnectionTimeout(positiveLong(
                "DB_POOL_CONNECTION_TIMEOUT_MS", 30_000
        ));
        config.setIdleTimeout(nonNegativeLong(
                "DB_POOL_IDLE_TIMEOUT_MS", 600_000
        ));
        config.setMaxLifetime(positiveLong(
                "DB_POOL_MAX_LIFETIME_MS", 1_800_000
        ));

        // A value of 0 disables leak detection. Use a sensible threshold
        // above the normal duration of a database operation.
        config.setLeakDetectionThreshold(nonNegativeLong(
                "DB_POOL_LEAK_DETECTION_MS", 0
        ));

        // HikariCP validates connections using JDBC driver support.
        config.setValidationTimeout(5_000);

        return config;
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }

    private static int positiveInt(String name, int defaultValue) {
        int value = Integer.parseInt(setting(name, String.valueOf(defaultValue)));
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be greater than zero.");
        }
        return value;
    }

    private static int nonNegativeInt(String name, int defaultValue) {
        int value = Integer.parseInt(setting(name, String.valueOf(defaultValue)));
        if (value < 0) {
            throw new IllegalArgumentException(name + " cannot be negative.");
        }
        return value;
    }

    private static long positiveLong(String name, long defaultValue) {
        long value = Long.parseLong(setting(name, String.valueOf(defaultValue)));
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be greater than zero.");
        }
        return value;
    }

    private static long nonNegativeLong(String name, long defaultValue) {
        long value = Long.parseLong(setting(name, String.valueOf(defaultValue)));
        if (value < 0) {
            throw new IllegalArgumentException(name + " cannot be negative.");
        }
        return value;
    }
}

/*
 * Pool sizing note:
 * There is no universal best maximum pool size. Choose it based on database
 * capacity, application concurrency, query duration, and the total number
 * of application instances. Avoid setting it arbitrarily high.
 *
 * Example:
 *   DB_POOL_MAX_SIZE=10
 *   DB_POOL_MIN_IDLE=2
 *   DB_POOL_CONNECTION_TIMEOUT_MS=30000
 *   DB_POOL_IDLE_TIMEOUT_MS=600000
 *   DB_POOL_MAX_LIFETIME_MS=1800000
 *   DB_POOL_LEAK_DETECTION_MS=0
 *
 * Leak detection reports a connection held longer than the threshold;
 * it does not automatically reclaim or close the connection.
 */
