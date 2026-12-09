import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Demonstrates monitoring HikariCP connection-pool metrics.
 *
 * Metrics include:
 * - Active connections: currently borrowed from the pool.
 * - Idle connections: available for borrowing.
 * - Total connections: active + idle connections in the pool.
 * - Threads awaiting connection: callers waiting for a connection.
 *
 * Prerequisites:
 * 1. Add HikariCP and MySQL Connector/J dependencies.
 * 2. Create the college_db database.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * This example uses a small pool to make pool activity easier to observe.
 */
public class JDBCConnectionPoolMetricsDemo {

    private static final String JDBC_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String USERNAME = setting("DB_USER", "root");
    private static final String PASSWORD = setting("DB_PASSWORD", "");

    public static void main(String[] args) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(JDBC_URL);
        config.setUsername(USERNAME);
        config.setPassword(PASSWORD);
        config.setPoolName("MetricsDemoPool");
        config.setMaximumPoolSize(3);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(10_000);

        ExecutorService workers = Executors.newFixedThreadPool(5);

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();

            System.out.println("Connection pool started.");
            printMetrics(pool, "Initial pool state");

            for (int task = 1; task <= 5; task++) {
                final int taskNumber = task;
                workers.submit(() -> runDatabaseTask(dataSource, taskNumber));
            }

            // Sample metrics while worker tasks are borrowing connections.
            for (int sample = 1; sample <= 5; sample++) {
                Thread.sleep(500);
                printMetrics(pool, "Pool snapshot " + sample);
            }

            workers.shutdown();
            if (!workers.awaitTermination(30, TimeUnit.SECONDS)) {
                workers.shutdownNow();
                System.err.println("Timed out waiting for database tasks to finish.");
            }

            printMetrics(pool, "Final pool state");

        } catch (SQLException e) {
            System.err.println("Database or pool error: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
            System.err.println("Monitoring interrupted.");
        } finally {
            workers.shutdownNow();
        }

        System.out.println("Connection pool metrics demo finished.");
    }

    private static void runDatabaseTask(
            HikariDataSource dataSource, int taskNumber) {
        try (Connection connection = dataSource.getConnection()) {
            System.out.println("Task " + taskNumber + " acquired a connection.");

            try (Statement statement = connection.createStatement();
                 ResultSet resultSet =
                         statement.executeQuery("SELECT CURRENT_TIMESTAMP")) {
                if (resultSet.next()) {
                    System.out.println("Task " + taskNumber
                            + " database time: " + resultSet.getTimestamp(1));
                }
            }

            // Briefly hold the connection so concurrent pool activity is visible.
            Thread.sleep(1_000);

        } catch (SQLException e) {
            System.err.println("Task " + taskNumber
                    + " failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Task " + taskNumber + " was interrupted.");
        }
    }

    private static void printMetrics(HikariPoolMXBean pool, String label) {
        if (pool == null) {
            System.out.println(label + ": pool metrics are not yet available.");
            return;
        }

        System.out.println("\n--- " + label + " ---");
        System.out.println("Active connections: "
                + pool.getActiveConnections());
        System.out.println("Idle connections: "
                + pool.getIdleConnections());
        System.out.println("Total connections: "
                + pool.getTotalConnections());
        System.out.println("Threads awaiting connection: "
                + pool.getThreadsAwaitingConnection());
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}
