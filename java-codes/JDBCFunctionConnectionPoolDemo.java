/*
 * Program 176: JDBCFunctionConnectionPoolDemo
 *
 * Demonstrates JDBC connection pooling with HikariCP while calling a
 * PostgreSQL stored function from multiple worker threads.
 *
 * Concepts:
 *   - HikariCP DataSource configuration
 *   - Reusing pooled connections instead of opening one per request
 *   - Borrowing and returning connections with try-with-resources
 *   - Pool sizing and connection timeout configuration
 *   - Concurrent function calls using ExecutorService
 *
 * Maven dependency:
 *
 *   <dependency>
 *       <groupId>com.zaxxer</groupId>
 *       <artifactId>HikariCP</artifactId>
 *       <version>6.3.0</version>
 *   </dependency>
 *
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
 * Note: The versions above are example dependency coordinates. Check your
 * project's dependency policy before upgrading or selecting versions.
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class JDBCFunctionConnectionPoolDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final int POOL_SIZE = 5;
    private static final int WORKER_COUNT = 10;
    private static final int CALLS_PER_WORKER = 20;

    private static final String FUNCTION_SQL =
            "SELECT jdbc_demo_pool_total_price(?, ?)";

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        setupDatabase();

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(DB_URL);
        config.setUsername(DB_USER);
        config.setPassword(DB_PASSWORD);
        config.setMaximumPoolSize(POOL_SIZE);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(10_000);
        config.setIdleTimeout(60_000);
        config.setMaxLifetime(30 * 60 * 1000);
        config.setPoolName("JDBCFunctionDemoPool");

        ExecutorService executor = Executors.newFixedThreadPool(WORKER_COUNT);
        AtomicInteger successfulCalls = new AtomicInteger();
        AtomicInteger failedCalls = new AtomicInteger();
        List<Future<?>> tasks = new ArrayList<>();

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            System.out.println("HikariCP pool started.");
            System.out.println("Maximum pool size: " + POOL_SIZE);
            System.out.println("Worker threads: " + WORKER_COUNT);

            long start = System.nanoTime();

            for (int i = 0; i < WORKER_COUNT; i++) {
                int workerId = i + 1;
                tasks.add(executor.submit(() -> runWorker(
                        workerId, dataSource, successfulCalls, failedCalls)));
            }

            for (Future<?> task : tasks) {
                try {
                    task.get();
                } catch (ExecutionException exception) {
                    failedCalls.incrementAndGet();
                    System.err.println("Worker task failed: "
                            + exception.getCause().getMessage());
                }
            }

            long elapsedMillis =
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            System.out.println("\n========== CONNECTION POOL REPORT ==========");
            System.out.println("Successful calls: " + successfulCalls.get());
            System.out.println("Failed calls: " + failedCalls.get());
            System.out.println("Elapsed time: " + elapsedMillis + " ms");
            System.out.println("Active connections: "
                    + dataSource.getHikariPoolMXBean().getActiveConnections());
            System.out.println("Idle connections: "
                    + dataSource.getHikariPoolMXBean().getIdleConnections());
            System.out.println("Total connections: "
                    + dataSource.getHikariPoolMXBean().getTotalConnections());
            System.out.println("============================================");

        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException exception) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void setupDatabase() {
        try (Connection connection =
                     java.sql.DriverManager.getConnection(
                             DB_URL, DB_USER, DB_PASSWORD);
             Statement statement = connection.createStatement()) {

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS jdbc_demo_pool_products (
                        product_id INTEGER PRIMARY KEY,
                        product_name VARCHAR(100) NOT NULL,
                        base_price NUMERIC(12, 2) NOT NULL
                            CHECK (base_price >= 0)
                    )
                    """);

            statement.execute("""
                    INSERT INTO jdbc_demo_pool_products
                        (product_id, product_name, base_price)
                    VALUES (1, 'Pooled Connection Product', 2000.00)
                    ON CONFLICT (product_id) DO UPDATE
                    SET product_name = EXCLUDED.product_name,
                        base_price = EXCLUDED.base_price
                    """);

            statement.execute("""
                    CREATE OR REPLACE FUNCTION jdbc_demo_pool_total_price(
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
                        FROM jdbc_demo_pool_products
                        WHERE product_id = p_product_id;

                        IF NOT FOUND THEN
                            RAISE EXCEPTION 'Product % not found', p_product_id
                                USING ERRCODE = 'P0002';
                        END IF;

                        RETURN ROUND(v_price * (1 + p_tax_rate), 2);
                    END;
                    $$
                    """);

        } catch (SQLException exception) {
            throw new IllegalStateException(
                    "Could not prepare the PostgreSQL demo objects.", exception);
        }
    }

    private static void runWorker(int workerId,
                                  HikariDataSource dataSource,
                                  AtomicInteger successfulCalls,
                                  AtomicInteger failedCalls) {
        for (int i = 0; i < CALLS_PER_WORKER; i++) {
            try (Connection connection = dataSource.getConnection();
                 PreparedStatement statement =
                         connection.prepareStatement(FUNCTION_SQL)) {

                statement.setInt(1, 1);
                statement.setBigDecimal(2, new BigDecimal("0.18"));

                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next() || resultSet.getBigDecimal(1) == null) {
                        throw new SQLException("Stored function returned no value.");
                    }

                    successfulCalls.incrementAndGet();
                }

            } catch (SQLException exception) {
                failedCalls.incrementAndGet();
                System.err.println("Worker " + workerId + " call failed: "
                        + exception.getMessage() + " (SQLState: "
                        + exception.getSQLState() + ")");
            }
        }
    }
}
