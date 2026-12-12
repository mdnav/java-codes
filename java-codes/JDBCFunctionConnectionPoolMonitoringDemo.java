/*
 * Program 177: JDBCFunctionConnectionPoolMonitoringDemo
 *
 * Monitors a HikariCP connection pool while concurrent workers call a
 * PostgreSQL stored function.
 *
 * Metrics demonstrated:
 *   - Active, idle, total, and waiting connections
 *   - Connection acquisition latency
 *   - Connection usage duration
 *   - Successful and failed function calls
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
 * Note: HikariPoolMXBean values are point-in-time snapshots. This example
 * collects basic timings in application code; it is not a replacement for
 * production metrics, tracing, or a dedicated monitoring system.
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

public class JDBCFunctionConnectionPoolMonitoringDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final int MAX_POOL_SIZE = 4;
    private static final int WORKER_COUNT = 8;
    private static final int CALLS_PER_WORKER = 50;

    private static final String FUNCTION_SQL =
            "SELECT jdbc_demo_pool_monitor_total(?, ?)";

    private static final AtomicLong SUCCESSFUL_CALLS = new AtomicLong();
    private static final AtomicLong FAILED_CALLS = new AtomicLong();
    private static final ConcurrentLinkedQueue<Long> ACQUISITION_TIMES =
            new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<Long> USAGE_TIMES =
            new ConcurrentLinkedQueue<>();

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
            config.setPoolName("FunctionMonitoringPool");
            config.setMaximumPoolSize(MAX_POOL_SIZE);
            config.setMinimumIdle(1);
            config.setConnectionTimeout(10_000);
            config.setIdleTimeout(60_000);
            config.setMaxLifetime(30 * 60 * 1000);

            try (HikariDataSource dataSource = new HikariDataSource(config)) {
                ExecutorService executor =
                        Executors.newFixedThreadPool(WORKER_COUNT);
                List<Future<?>> tasks = new ArrayList<>();

                System.out.println("Connection pool monitoring started.");
                System.out.println("Maximum pool size: " + MAX_POOL_SIZE);
                System.out.println("Worker threads: " + WORKER_COUNT);

                long start = System.nanoTime();

                for (int i = 0; i < WORKER_COUNT; i++) {
                    int workerId = i + 1;
                    tasks.add(executor.submit(() ->
                            runWorker(workerId, dataSource)));
                }

                // Display periodic snapshots while workers are running.
                boolean workersRunning = true;
                while (workersRunning) {
                    workersRunning = false;
                    for (Future<?> task : tasks) {
                        if (!task.isDone()) {
                            workersRunning = true;
                            break;
                        }
                    }

                    printPoolSnapshot(dataSource);
                    if (workersRunning) {
                        Thread.sleep(500);
                    }
                }

                for (Future<?> task : tasks) {
                    try {
                        task.get();
                    } catch (ExecutionException exception) {
                        FAILED_CALLS.incrementAndGet();
                        System.err.println("Worker task failed: "
                                + exception.getCause().getMessage());
                    }
                }

                executor.shutdown();
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }

                long elapsedMillis =
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

                System.out.println("\n========== POOL MONITORING REPORT ==========");
                System.out.println("Successful calls: " + SUCCESSFUL_CALLS.get());
                System.out.println("Failed calls: " + FAILED_CALLS.get());
                System.out.println("Elapsed time: " + elapsedMillis + " ms");
                printTimingStatistics("Connection acquisition", ACQUISITION_TIMES);
                printTimingStatistics("Connection usage", USAGE_TIMES);
                printPoolSnapshot(dataSource);
                System.out.println("============================================");

            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.err.println("Monitoring interrupted.");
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
                    CREATE TABLE IF NOT EXISTS jdbc_demo_pool_monitor_products (
                        product_id INTEGER PRIMARY KEY,
                        product_name VARCHAR(100) NOT NULL,
                        base_price NUMERIC(12, 2) NOT NULL
                            CHECK (base_price >= 0)
                    )
                    """);

            statement.execute("""
                    INSERT INTO jdbc_demo_pool_monitor_products
                        (product_id, product_name, base_price)
                    VALUES (1, 'Pool Monitor Product', 3000.00)
                    ON CONFLICT (product_id) DO UPDATE
                    SET product_name = EXCLUDED.product_name,
                        base_price = EXCLUDED.base_price
                    """);

            statement.execute("""
                    CREATE OR REPLACE FUNCTION jdbc_demo_pool_monitor_total(
                        p_product_id INTEGER,
                        p_tax_rate NUMERIC
                    )
                    RETURNS NUMERIC(12, 2)
                    LANGUAGE plpgsql
                    STABLE
                    AS $$
                    DECLARE
                        v_price NUMERIC(12, 2);
                    BEGIN
                        IF p_tax_rate IS NULL OR p_tax_rate < 0 OR p_tax_rate > 1 THEN
                            RAISE EXCEPTION 'Tax rate must be between 0 and 1'
                                USING ERRCODE = '22023';
                        END IF;

                        SELECT base_price INTO v_price
                        FROM jdbc_demo_pool_monitor_products
                        WHERE product_id = p_product_id;

                        IF NOT FOUND THEN
                            RAISE EXCEPTION 'Product % not found', p_product_id
                                USING ERRCODE = 'P0002';
                        END IF;

                        RETURN ROUND(v_price * (1 + p_tax_rate), 2);
                    END;
                    $$
                    """);
        }
    }

    private static void runWorker(int workerId,
                                  HikariDataSource dataSource) {
        for (int i = 0; i < CALLS_PER_WORKER; i++) {
            long acquisitionStart = System.nanoTime();

            try (Connection connection = dataSource.getConnection()) {
                long acquiredAt = System.nanoTime();
                ACQUISITION_TIMES.add(acquiredAt - acquisitionStart);

                try (PreparedStatement statement =
                             connection.prepareStatement(FUNCTION_SQL)) {
                    statement.setInt(1, 1);
                    statement.setBigDecimal(2, new BigDecimal("0.18"));

                    try (ResultSet resultSet = statement.executeQuery()) {
                        if (!resultSet.next()
                                || resultSet.getBigDecimal(1) == null) {
                            throw new SQLException("Function returned no value.");
                        }
                    }
                } finally {
                    USAGE_TIMES.add(System.nanoTime() - acquiredAt);
                }

                SUCCESSFUL_CALLS.incrementAndGet();

            } catch (SQLException exception) {
                FAILED_CALLS.incrementAndGet();
                System.err.println("Worker " + workerId + " failed: "
                        + exception.getMessage() + " (SQLState: "
                        + exception.getSQLState() + ")");
            }
        }
    }

    private static void printPoolSnapshot(HikariDataSource dataSource) {
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();

        if (pool == null) {
            System.out.println("Pool metrics are not currently available.");
            return;
        }

        System.out.printf(
                "Pool snapshot | active=%d idle=%d total=%d waiting=%d%n",
                pool.getActiveConnections(),
                pool.getIdleConnections(),
                pool.getTotalConnections(),
                pool.getThreadsAwaitingConnection());
    }

    private static void printTimingStatistics(
            String label, ConcurrentLinkedQueue<Long> samples) {
        List<Long> sorted = new ArrayList<>(samples);

        if (sorted.isEmpty()) {
            System.out.println(label + ": no samples collected.");
            return;
        }

        Collections.sort(sorted);
        long total = 0;
        for (long sample : sorted) {
            total += sample;
        }

        double averageMicros = total / (double) sorted.size() / 1_000.0;
        double minMicros = sorted.get(0) / 1_000.0;
        double maxMicros = sorted.get(sorted.size() - 1) / 1_000.0;
        int p95Index = Math.max(0,
                (int) Math.ceil(sorted.size() * 0.95) - 1);
        double p95Micros = sorted.get(p95Index) / 1_000.0;

        System.out.printf(
                "%s | samples=%d average=%.2f µs min=%.2f µs max=%.2f µs p95≈%.2f µs%n",
                label, sorted.size(), averageMicros, minMicros,
                maxMicros, p95Micros);
    }
}
