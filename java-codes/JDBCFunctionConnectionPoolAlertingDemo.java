/*
 * Program 185: JDBC Function Connection Pool Alerting Demo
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
 * Demonstrates application-level alerts based on HikariCP pool metrics:
 *   - High active-connection utilization.
 *   - Threads waiting for a connection.
 *   - Pool capacity fully in use.
 *   - Connection acquisition timeout.
 *
 * Alerts are printed to the console. A production system should export
 * metrics to a monitoring platform and route alerts through an alert manager.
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

public class JDBCFunctionConnectionPoolAlertingDemo {

    private static final int WORKER_COUNT = 8;
    private static final int CALLS_PER_WORKER = 4;
    private static final int MAX_POOL_SIZE = 3;
    private static final int UTILIZATION_ALERT_PERCENT = 80;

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
        config.setPoolName("AlertingDemoPool");
        config.setMaximumPoolSize(MAX_POOL_SIZE);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(1500);

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            ExecutorService workers = Executors.newFixedThreadPool(WORKER_COUNT);

            try {
                for (int worker = 1; worker <= WORKER_COUNT; worker++) {
                    final int workerId = worker;
                    workers.submit(() -> runWorker(dataSource, workerId));
                }

                workers.shutdown();

                while (!workers.awaitTermination(300, TimeUnit.MILLISECONDS)) {
                    inspectPoolAndAlert(dataSource);
                }

                inspectPoolAndAlert(dataSource);
            } catch (InterruptedException e) {
                workers.shutdownNow();
                Thread.currentThread().interrupt();
                System.err.println("[ALERT] Monitoring loop interrupted.");
            } finally {
                if (!workers.isTerminated()) {
                    workers.shutdownNow();
                    try {
                        if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                            System.err.println("[ALERT] Worker tasks did not stop in time.");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("[ALERT] Could not initialize or close pool: "
                    + e.getMessage());
        }
    }

    private static void runWorker(HikariDataSource dataSource, int workerId) {
        for (int call = 1; call <= CALLS_PER_WORKER; call++) {
            try {
                int input = workerId * 10 + call;

                // Hold the connection briefly to make pool pressure observable.
                try (Connection connection = dataSource.getConnection()) {
                    Thread.sleep(500);

                    try (PreparedStatement statement =
                                 connection.prepareStatement("SELECT calculate_value(?)")) {
                        statement.setInt(1, input);

                        try (ResultSet resultSet = statement.executeQuery()) {
                            if (resultSet.next()) {
                                System.out.println("Worker " + workerId + " result: "
                                        + resultSet.getInt(1));
                            }
                        }
                    }
                }
            } catch (SQLException e) {
                if (isConnectionTimeout(e)) {
                    System.err.println("[ALERT] Worker " + workerId
                            + " could not acquire a connection before timeout.");
                } else {
                    System.err.println("Worker " + workerId + " SQL error: "
                            + e.getMessage());
                }
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void inspectPoolAndAlert(HikariDataSource dataSource) {
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();

        if (pool == null) {
            System.err.println("[WARN] Pool metrics are unavailable.");
            return;
        }

        int active = pool.getActiveConnections();
        int idle = pool.getIdleConnections();
        int total = pool.getTotalConnections();
        int waiting = pool.getThreadsAwaitingConnection();
        int utilization = dataSource.getMaximumPoolSize() == 0 ? 0
                : (int) Math.round(active * 100.0 / dataSource.getMaximumPoolSize());

        System.out.printf(
                "Pool snapshot | active=%d idle=%d total=%d waiting=%d utilization=%d%%%n",
                active, idle, total, waiting, utilization);

        if (utilization >= UTILIZATION_ALERT_PERCENT) {
            System.err.println("[ALERT] High connection pool utilization: "
                    + utilization + "%");
        }

        if (waiting > 0) {
            System.err.println("[ALERT] " + waiting
                    + " thread(s) waiting for a database connection.");
        }

        if (total >= dataSource.getMaximumPoolSize()
                && active >= dataSource.getMaximumPoolSize()) {
            System.err.println("[ALERT] Connection pool is at full active capacity.");
        }
    }

    private static boolean isConnectionTimeout(SQLException exception) {
        for (SQLException current = exception; current != null;
             current = current.getNextException()) {
            if (current instanceof java.sql.SQLTransientConnectionException) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
