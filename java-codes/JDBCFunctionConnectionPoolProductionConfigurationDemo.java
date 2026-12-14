/*
 * Program 188: JDBC Function Connection Pool Production Configuration Demo
 *
 * Dependencies (Maven):
 *   com.zaxxer:HikariCP
 *   org.postgresql:postgresql
 *
 * Required environment variables:
 *   DB_URL
 *   DB_USER
 *   DB_PASSWORD
 *
 * Optional environment variables:
 *   DB_POOL_NAME          (default: ProductionDemoPool)
 *   DB_POOL_SIZE          (default: 10)
 *   DB_MIN_IDLE           (default: 2)
 *   DB_CONNECTION_TIMEOUT (default: 30000 milliseconds)
 *   DB_IDLE_TIMEOUT       (default: 600000 milliseconds)
 *   DB_MAX_LIFETIME       (default: 1800000 milliseconds)
 *
 * PostgreSQL function:
 *   CREATE OR REPLACE FUNCTION calculate_value(input_value INTEGER)
 *   RETURNS INTEGER
 *   LANGUAGE SQL
 *   IMMUTABLE
 *   AS $$ SELECT input_value * 10; $$;
 *
 * Demonstrates a production-oriented configuration pattern:
 *   - No credentials are hard-coded in source.
 *   - Pool settings are externally configurable.
 *   - Configuration values are validated before pool creation.
 *   - Connections and statements use try-with-resources.
 *   - A lightweight startup check verifies database access.
 *
 * Important:
 * Pool sizes and timeout values must be chosen for the application's workload
 * and database capacity. This example is a starting point, not a universal
 * production configuration. Use a secrets manager in deployed environments.
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public class JDBCFunctionConnectionPoolProductionConfigurationDemo {

    public static void main(String[] args) {
        String jdbcUrl = requiredEnvironmentVariable("DB_URL");
        String username = requiredEnvironmentVariable("DB_USER");
        String password = requiredEnvironmentVariable("DB_PASSWORD");

        if (jdbcUrl == null || username == null || password == null) {
            System.err.println("Startup cancelled: required database settings are missing.");
            return;
        }

        int maximumPoolSize = readPositiveInt("DB_POOL_SIZE", 10);
        int minimumIdle = readNonNegativeInt("DB_MIN_IDLE", 2);
        long connectionTimeout = readPositiveLong("DB_CONNECTION_TIMEOUT", 30000);
        long idleTimeout = readNonNegativeLong("DB_IDLE_TIMEOUT", 600000);
        long maxLifetime = readPositiveLong("DB_MAX_LIFETIME", 1800000);
        String poolName = readString("DB_POOL_NAME", "ProductionDemoPool");

        if (minimumIdle > maximumPoolSize) {
            System.err.println("DB_MIN_IDLE cannot be greater than DB_POOL_SIZE.");
            return;
        }

        HikariConfig config = new HikariConfig();
        config.setPoolName(poolName);
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);

        config.setMaximumPoolSize(maximumPoolSize);
        config.setMinimumIdle(minimumIdle);
        config.setConnectionTimeout(connectionTimeout);
        config.setIdleTimeout(idleTimeout);
        config.setMaxLifetime(maxLifetime);
        config.setValidationTimeout(5000);

        // Keep startup behavior predictable: pool initialization is explicit.
        config.setInitializationFailTimeout(10000);

        System.out.println("Starting connection pool with validated settings...");
        printNonSecretConfiguration(poolName, maximumPoolSize, minimumIdle,
                connectionTimeout, idleTimeout, maxLifetime);

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            runStartupHealthCheck(dataSource);
            int result = callDatabaseFunction(dataSource, 15);

            System.out.println("Database function result: " + result);
            System.out.println("Application database startup check: SUCCESS");
        } catch (SQLException e) {
            System.err.println("Database startup or operation failed: " + e.getMessage());
            System.err.println("Check database availability, credentials, network access, "
                    + "and PostgreSQL function deployment.");
        }
    }

    private static void runStartupHealthCheck(HikariDataSource dataSource)
            throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT 1");
             ResultSet resultSet = statement.executeQuery()) {

            if (!resultSet.next() || resultSet.getInt(1) != 1) {
                throw new SQLException("Database health check returned an unexpected value.");
            }
        }
        System.out.println("Database connectivity check: PASS");
    }

    private static int callDatabaseFunction(HikariDataSource dataSource, int input)
            throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement =
                     connection.prepareStatement("SELECT calculate_value(?)")) {

            statement.setInt(1, input);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("calculate_value returned no result.");
                }
                return resultSet.getInt(1);
            }
        }
    }

    private static void printNonSecretConfiguration(String poolName,
                                                     int maximumPoolSize,
                                                     int minimumIdle,
                                                     long connectionTimeout,
                                                     long idleTimeout,
                                                     long maxLifetime) {
        System.out.println("\n=== CONNECTION POOL CONFIGURATION ===");
        System.out.println("Pool name             : " + poolName);
        System.out.println("Maximum pool size     : " + maximumPoolSize);
        System.out.println("Minimum idle          : " + minimumIdle);
        System.out.println("Connection timeout    : " + connectionTimeout + " ms");
        System.out.println("Idle timeout           : " + idleTimeout + " ms");
        System.out.println("Maximum lifetime      : " + maxLifetime + " ms");
        System.out.println("Database password     : [not displayed]");
        System.out.println("=====================================\n");
    }

    private static String requiredEnvironmentVariable(String name) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            System.err.println("Missing required environment variable: " + name);
            return null;
        }
        return value.trim();
    }

    private static String readString(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.trim().isEmpty() ? defaultValue : value.trim();
    }

    private static int readPositiveInt(String name, int defaultValue) {
        long value = readPositiveLong(name, defaultValue);
        if (value > Integer.MAX_VALUE) {
            System.err.println(name + " is too large; using default " + defaultValue);
            return defaultValue;
        }
        return (int) value;
    }

    private static int readNonNegativeInt(String name, int defaultValue) {
        long value = readNonNegativeLong(name, defaultValue);
        if (value > Integer.MAX_VALUE) {
            System.err.println(name + " is too large; using default " + defaultValue);
            return defaultValue;
        }
        return (int) value;
    }

    private static long readPositiveLong(String name, long defaultValue) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed > 0) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // Fall through to the documented default.
        }
        System.err.println("Invalid " + name + "; using default " + defaultValue);
        return defaultValue;
    }

    private static long readNonNegativeLong(String name, long defaultValue) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed >= 0) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // Fall through to the documented default.
        }
        System.err.println("Invalid " + name + "; using default " + defaultValue);
        return defaultValue;
    }
}
