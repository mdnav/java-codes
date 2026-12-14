/*
 * Program 183: JDBC Function Connection Pool Health Check Demo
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
 * Demonstrates:
 *   1. Checking whether a connection can be borrowed from the pool.
 *   2. Validating a borrowed connection with Connection.isValid().
 *   3. Running a lightweight database query.
 *   4. Reading HikariCP pool metrics.
 *
 * A successful pool-level check is not a guarantee that every future
 * database operation will succeed. Health checks are point-in-time signals.
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;

public class JDBCFunctionConnectionPoolHealthCheckDemo {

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
        config.setPoolName("HealthCheckDemoPool");
        config.setMaximumPoolSize(5);
        config.setConnectionTimeout(3000);
        config.setValidationTimeout(2000);

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            System.out.println("=== CONNECTION POOL HEALTH CHECK ===");

            boolean healthy = checkDatabaseHealth(dataSource);
            printPoolMetrics(dataSource);

            if (healthy) {
                System.out.println("\nOverall status: HEALTHY");
            } else {
                System.out.println("\nOverall status: UNHEALTHY");
            }
        } catch (SQLException e) {
            System.err.println("Unable to initialize or close the pool: " + e.getMessage());
        }
    }

    private static boolean checkDatabaseHealth(HikariDataSource dataSource) {
        long start = System.nanoTime();

        try (Connection connection = dataSource.getConnection()) {
            boolean valid = connection.isValid(2);
            if (!valid) {
                System.err.println("Connection validation failed.");
                return false;
            }

            // A lightweight query checks that the database can execute SQL.
            try (PreparedStatement statement = connection.prepareStatement("SELECT 1");
                 ResultSet resultSet = statement.executeQuery()) {

                if (!resultSet.next() || resultSet.getInt(1) != 1) {
                    System.err.println("Database health query returned an unexpected result.");
                    return false;
                }
            }

            // Verify that the application's expected function is callable too.
            try (PreparedStatement statement =
                         connection.prepareStatement("SELECT calculate_value(?)")) {
                statement.setInt(1, 7);

                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next() || resultSet.getInt(1) != 70) {
                        System.err.println("Database function health check failed.");
                        return false;
                    }
                }
            }

            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            System.out.println("Connection validation: PASS");
            System.out.println("Database query: PASS");
            System.out.println("Function query: PASS");
            System.out.println("Health check duration: " + elapsedMs + " ms");
            return true;

        } catch (SQLException e) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            System.err.println("Health check failed after " + elapsedMs + " ms: "
                    + e.getMessage());
            return false;
        }
    }

    private static void printPoolMetrics(HikariDataSource dataSource) {
        HikariPoolMXBean poolBean = dataSource.getHikariPoolMXBean();

        if (poolBean == null) {
            System.out.println("\nPool metrics are not currently available.");
            return;
        }

        System.out.println("\n=== POOL METRICS ===");
        System.out.println("Active connections: " + poolBean.getActiveConnections());
        System.out.println("Idle connections: " + poolBean.getIdleConnections());
        System.out.println("Total connections: " + poolBean.getTotalConnections());
        System.out.println("Waiting threads: " + poolBean.getThreadsAwaitingConnection());
        System.out.println("Configured maximum pool size: "
                + dataSource.getMaximumPoolSize());
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
