/*
 * Program 184: JDBC Function Connection Pool Metrics Dashboard Demo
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
 * Demonstrates a simple terminal dashboard that samples HikariCP metrics
 * while database function calls are executed.
 *
 * Metrics are point-in-time observations. They are useful for learning and
 * diagnostics, but are not a replacement for production monitoring,
 * alerting, or time-series metric storage.
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class JDBCFunctionConnectionPoolMetricsDashboardDemo {

    private static final int WORKER_COUNT = 4;
    private static final int CALLS_PER_WORKER = 5;
    private static final int SAMPLE_INTERVAL_MS = 500;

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
        config.setPoolName("MetricsDashboardPool");
        config.setMaximumPoolSize(3);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(5000);

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            ExecutorService workers = Executors.newFixedThreadPool(WORKER_COUNT);

            try {
                System.out.println("Starting database workload...");
                for (int workerId = 1; workerId <= WORKER_COUNT; workerId++) {
                    final int id = workerId;
                    workers.submit(() -> runWorker(dataSource, id));
                }

                workers.shutdown();

                while (!workers.awaitTermination(SAMPLE_INTERVAL_MS,
                        TimeUnit.MILLISECONDS)) {
                    printDashboard(dataSource, "WORKLOAD RUNNING");
                }

                printDashboard(dataSource, "WORKLOAD COMPLETED");
            } catch (InterruptedException e) {
                workers.shutdownNow();
                Thread.currentThread().interrupt();
                System.err.println("Dashboard interrupted.");
            } finally {
                if (!workers.isTerminated()) {
                    workers.shutdownNow();
                    try {
                        if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                            System.err.println("Some worker tasks did not stop in time.");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("Could not initialize or close the connection pool: "
                    + e.getMessage());
        }
    }

    private static void runWorker(HikariDataSource dataSource, int workerId) {
        for (int call = 1; call <= CALLS_PER_WORKER; call++) {
            try {
                int input = workerId * 100 + call;
                int result = callDatabaseFunction(dataSource, input);
                System.out.println("Worker " + workerId + " | input=" + input
                        + " | result=" + result);
                Thread.sleep(250);
            } catch (SQLException e) {
                System.err.println("Worker " + workerId + " database error: "
                        + e.getMessage());
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static int callDatabaseFunction(HikariDataSource dataSource, int input)
            throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement =
                     connection.prepareStatement("SELECT calculate_value(?)")) {
            statement.setInt(1, input);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("Function returned no result.");
                }
                return resultSet.getInt(1);
            }
        }
    }

    private static void printDashboard(HikariDataSource dataSource, String status) {
        HikariPoolMXBean metrics = dataSource.getHikariPoolMXBean();

        if (metrics == null) {
            System.out.println("Pool metrics are unavailable.");
            return;
        }

        int active = metrics.getActiveConnections();
        int idle = metrics.getIdleConnections();
        int total = metrics.getTotalConnections();
        int waiting = metrics.getThreadsAwaitingConnection();
        int maximum = dataSource.getMaximumPoolSize();

        System.out.println("\n==================================================");
        System.out.println("       JDBC CONNECTION POOL METRICS DASHBOARD");
        System.out.println("==================================================");
        System.out.println("Status                 : " + status);
        System.out.println("Active connections     : " + active);
        System.out.println("Idle connections       : " + idle);
        System.out.println("Total connections      : " + total);
        System.out.println("Waiting threads        : " + waiting);
        System.out.println("Maximum pool size      : " + maximum);
        System.out.println("Pool utilization       : "
                + percentage(active, maximum) + "%");
        System.out.println("==================================================\n");
    }

    private static int percentage(int active, int maximum) {
        if (maximum <= 0) {
            return 0;
        }
        return (int) Math.round((active * 100.0) / maximum);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
