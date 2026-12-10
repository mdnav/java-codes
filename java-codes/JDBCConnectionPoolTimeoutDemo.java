import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Demonstrates HikariCP connection acquisition timeouts and pool exhaustion.
 *
 * A small pool is deliberately used while more worker tasks request
 * connections. Some workers may wait; a worker that cannot acquire a
 * connection before connectionTimeout expires receives SQLException.
 *
 * Prerequisites:
 * 1. Add HikariCP and MySQL Connector/J dependencies.
 * 2. Start MySQL and create the college_db database.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 */
public class JDBCConnectionPoolTimeoutDemo {

    private static final String JDBC_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String USERNAME = setting("DB_USER", "root");
    private static final String PASSWORD = setting("DB_PASSWORD", "");

    private static final int POOL_SIZE = 2;
    private static final int WORKER_COUNT = 5;
    private static final long CONNECTION_TIMEOUT_MS = 2_000;

    public static void main(String[] args) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(JDBC_URL);
        config.setUsername(USERNAME);
        config.setPassword(PASSWORD);
        config.setPoolName("TimeoutDemoPool");
        config.setMaximumPoolSize(POOL_SIZE);
        config.setMinimumIdle(POOL_SIZE);
        config.setConnectionTimeout(CONNECTION_TIMEOUT_MS);

        ExecutorService executor = Executors.newFixedThreadPool(WORKER_COUNT);
        CountDownLatch ready = new CountDownLatch(WORKER_COUNT);
        CountDownLatch start = new CountDownLatch(1);
        List<java.util.concurrent.Future<?>> tasks = new ArrayList<>();

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            System.out.println("Pool size: " + POOL_SIZE);
            System.out.println("Worker count: " + WORKER_COUNT);
            System.out.println("Connection timeout: "
                    + CONNECTION_TIMEOUT_MS + " ms");
            System.out.println("\nStarting concurrent connection requests...");

            for (int i = 1; i <= WORKER_COUNT; i++) {
                final int workerId = i;
                tasks.add(executor.submit(() -> {
                    ready.countDown();

                    try {
                        start.await();
                        runWorker(dataSource, workerId);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        System.err.println("Worker " + workerId + " interrupted.");
                    }
                }));
            }

            if (!ready.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Workers did not become ready in time.");
            }

            start.countDown();

            for (java.util.concurrent.Future<?> task : tasks) {
                try {
                    task.get(15, TimeUnit.SECONDS);
                } catch (java.util.concurrent.TimeoutException e) {
                    System.err.println("A worker did not finish before the overall deadline.");
                } catch (java.util.concurrent.ExecutionException e) {
                    System.err.println("Worker failed: " + e.getCause());
                }
            }

        } catch (SQLException e) {
            System.err.println("Could not start or use the connection pool: "
                    + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Main thread interrupted.");
        } finally {
            start.countDown();
            executor.shutdownNow();

            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    System.err.println("Some worker threads did not terminate promptly.");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        System.out.println("\nTimeout demonstration finished.");
    }

    private static void runWorker(HikariDataSource dataSource, int workerId) {
        System.out.println("Worker " + workerId + " requesting a connection...");

        try (Connection connection = dataSource.getConnection()) {
            System.out.println("Worker " + workerId + " acquired a connection.");

            // Hold the connection briefly so the small pool becomes contended.
            Thread.sleep(4_000);

            System.out.println("Worker " + workerId
                    + " completed; connection will be returned to the pool.");

        } catch (SQLException e) {
            System.err.println("Worker " + workerId
                    + " could not acquire/use a connection: " + e.getMessage());
            System.err.println("This can occur when the pool is exhausted and "
                    + "the acquisition timeout expires.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Worker " + workerId + " interrupted while holding a connection.");
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Experiment:
 * 1. Run with POOL_SIZE = 2 and WORKER_COUNT = 5.
 * 2. Increase CONNECTION_TIMEOUT_MS and observe how long waiting workers wait.
 * 3. Increase POOL_SIZE and compare the number of acquisition timeouts.
 *
 * Important:
 * - A connection acquisition timeout is not the same as a SQL query timeout.
 * - Keep connection scopes short; always close borrowed connections.
 * - Do not solve pool exhaustion simply by setting an enormous pool size.
 * - Size the pool according to database capacity and measured workload.
 */
