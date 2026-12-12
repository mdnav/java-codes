/*
 * Program 179: JDBCFunctionConnectionPoolTimeoutDemo
 *
 * Demonstrates HikariCP connection acquisition timeouts and pool exhaustion.
 * A small pool is deliberately configured, then worker tasks hold connections
 * briefly while additional tasks request connections.
 *
 * Concepts:
 *   - HikariCP connectionTimeout
 *   - Borrowing and returning pooled connections
 *   - Threads waiting for a connection
 *   - Handling SQLTransientConnectionException
 *   - Observing pool metrics while requests are waiting
 *
 * Maven dependencies:
 *
 *   <dependency>
 *       <groupId>com.zaxxer</groupId>
 *       <artifactId>HikariCP</artifactId>
 *       <version>6.3.0</version>
 *   </dependency>
 *   <dependency>
 *       <groupId>org.postgresql</groupId>
 *       <artifactId>postgresql</artifactId>
 *       <version>42.7.7</version>
 *   </dependency>
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Run against a database you own. The deliberately small pool and short
 * timeout are for learning only, not recommended production settings.
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

public class JDBCFunctionConnectionPoolTimeoutDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final int MAX_POOL_SIZE = 2;
    private static final int WORKER_COUNT = 5;
    private static final long CONNECTION_TIMEOUT_MS = 1500;
    private static final long CONNECTION_HOLD_MS = 3000;

    private static final String FUNCTION_SQL =
            "SELECT jdbc_demo_pool_timeout_value(?)";

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        try {
            setupDatabase();

            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(DB_URL);
            config.setUsername(DB_USER);
            config.setPassword(DB_PASSWORD);
            config.setPoolName("ConnectionTimeoutLearningPool");
            config.setMaximumPoolSize(MAX_POOL_SIZE);
            config.setMinimumIdle(0);
            config.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
            config.setInitializationFailTimeout(10_000);

            try (HikariDataSource dataSource = new HikariDataSource(config)) {
                ExecutorService executor =
                        Executors.newFixedThreadPool(WORKER_COUNT);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> tasks = new ArrayList<>();

                System.out.println("Pool size: " + MAX_POOL_SIZE);
                System.out.println("Worker count: " + WORKER_COUNT);
                System.out.println("Connection timeout: "
                        + CONNECTION_TIMEOUT_MS + " ms");
                System.out.println("\nStarting concurrent connection requests...");

                for (int i = 0; i < WORKER_COUNT; i++) {
                    int workerId = i + 1;
                    tasks.add(executor.submit(() ->
                            runWorker(workerId, dataSource, start)));
                }

                start.countDown();
                monitorPool(dataSource, tasks);

                for (Future<?> task : tasks) {
                    try {
                        task.get();
                    } catch (ExecutionException exception) {
                        System.err.println("Worker task failed: "
                                + exception.getCause().getMessage());
                    }
                }

                executor.shutdown();
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }

                System.out.println("\nAll worker tasks finished.");
                printPoolMetrics(dataSource);

            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.err.println("Demo interrupted.");
        } catch (SQLException exception) {
            System.err.println("Database setup failed: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void setupDatabase() throws SQLException {
        try (Connection connection =
                     java.sql.DriverManager.getConnection(
                             DB_URL, DB_USER, DB_PASSWORD);
             Statement statement = connection.createStatement()) {

            statement.execute("""
                    CREATE OR REPLACE FUNCTION jdbc_demo_pool_timeout_value(
                        p_value INTEGER
                    )
                    RETURNS INTEGER
                    LANGUAGE SQL
                    IMMUTABLE
                    AS $$
                        SELECT p_value
                    $$
                    """);
        }
    }

    private static void runWorker(int workerId,
                                  HikariDataSource dataSource,
                                  CountDownLatch start) {
        try {
            start.await();
            long requestStart = System.nanoTime();

            try (Connection connection = dataSource.getConnection()) {
                long acquiredMillis = TimeUnit.NANOSECONDS.toMillis(
                        System.nanoTime() - requestStart);

                System.out.printf("Worker %d acquired a connection after %d ms.%n",
                        workerId, acquiredMillis);

                try (PreparedStatement statement =
                             connection.prepareStatement(FUNCTION_SQL)) {
                    statement.setInt(1, workerId);

                    try (ResultSet resultSet = statement.executeQuery()) {
                        if (resultSet.next()) {
                            System.out.println("Worker " + workerId
                                    + " function result: " + resultSet.getInt(1));
                        }
                    }
                }

                // Deliberately hold the connection to demonstrate pool pressure.
                Thread.sleep(CONNECTION_HOLD_MS);
                System.out.println("Worker " + workerId
                        + " is returning its connection.");

            } catch (SQLTransientConnectionException exception) {
                System.out.println("Worker " + workerId
                        + " timed out waiting for a connection: "
                        + exception.getMessage());
            } catch (SQLException exception) {
                System.err.println("Worker " + workerId
                        + " database error: " + exception.getMessage()
                        + " (SQLState: " + exception.getSQLState() + ")");
            }

        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.out.println("Worker " + workerId + " interrupted.");
        }
    }

    private static void monitorPool(HikariDataSource dataSource,
                                    List<Future<?>> tasks)
            throws InterruptedException {
        boolean running = true;

        while (running) {
            running = false;
            for (Future<?> task : tasks) {
                if (!task.isDone()) {
                    running = true;
                    break;
                }
            }

            printPoolMetrics(dataSource);

            if (running) {
                Thread.sleep(300);
            }
        }
    }

    private static void printPoolMetrics(HikariDataSource dataSource) {
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();

        if (pool == null) {
            System.out.println("Pool metrics unavailable.");
            return;
        }

        System.out.printf(
                "Pool metrics | active=%d idle=%d total=%d waiting=%d%n",
                pool.getActiveConnections(),
                pool.getIdleConnections(),
                pool.getTotalConnections(),
                pool.getThreadsAwaitingConnection());
    }
}
