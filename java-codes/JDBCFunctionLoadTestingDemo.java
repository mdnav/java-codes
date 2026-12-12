/*
 * Program 174: JDBCFunctionLoadTestingDemo
 *
 * Demonstrates a small concurrent load test against a PostgreSQL stored
 * function using a fixed-size Java thread pool.
 *
 * It reports:
 *   - Number of attempted, successful, and failed calls
 *   - Total elapsed time and throughput
 *   - Average, minimum, maximum, and approximate p95 latency
 *
 * Each worker obtains its own JDBC connection. Connections are not shared
 * across threads. This is a learning load test, not a production-grade
 * benchmark; use a connection pool and a dedicated load-testing tool for
 * realistic tests.
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - PostgreSQL JDBC driver: org.postgresql:postgresql
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 */

import java.math.BigDecimal;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class JDBCFunctionLoadTestingDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final int PRODUCT_ID = 1;
    private static final int THREAD_COUNT = 8;
    private static final int CALLS_PER_THREAD = 100;

    private static final String FUNCTION_SQL =
            "SELECT jdbc_demo_load_test_total_price(?, ?)";

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        try {
            setupDatabase();

            int totalCalls = THREAD_COUNT * CALLS_PER_THREAD;
            ExecutorService executor =
                    Executors.newFixedThreadPool(THREAD_COUNT);
            CountDownLatch ready = new CountDownLatch(THREAD_COUNT);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<List<Long>>> futures = new ArrayList<>();

            System.out.printf(
                    "Starting load test: %d threads, %d calls per thread, %d total calls%n",
                    THREAD_COUNT, CALLS_PER_THREAD, totalCalls);

            long testStart = System.nanoTime();

            for (int worker = 0; worker < THREAD_COUNT; worker++) {
                final int workerId = worker + 1;
                futures.add(executor.submit(() ->
                        runWorker(workerId, ready, start)));
            }

            ready.await();
            testStart = System.nanoTime();
            start.countDown();

            List<Long> latencies = new ArrayList<>();
            AtomicInteger successes = new AtomicInteger();
            AtomicInteger failures = new AtomicInteger();

            for (Future<List<Long>> future : futures) {
                try {
                    List<Long> workerLatencies = future.get();
                    latencies.addAll(workerLatencies);
                    successes.addAndGet(workerLatencies.size());
                    failures.addAndGet(CALLS_PER_THREAD - workerLatencies.size());
                } catch (ExecutionException exception) {
                    failures.addAndGet(CALLS_PER_THREAD);
                    System.err.println("Worker failed: "
                            + exception.getCause().getMessage());
                }
            }

            long elapsedNanos = System.nanoTime() - testStart;
            executor.shutdown();
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }

            printReport(totalCalls, successes.get(), failures.get(),
                    elapsedNanos, latencies);

        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.err.println("Load test interrupted.");
        } catch (SQLException exception) {
            System.err.println("Database setup failed: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void setupDatabase() throws SQLException {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
             Statement statement = connection.createStatement()) {

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS jdbc_demo_load_products (
                        product_id INTEGER PRIMARY KEY,
                        product_name VARCHAR(100) NOT NULL,
                        base_price NUMERIC(12, 2) NOT NULL
                            CHECK (base_price >= 0)
                    )
                    """);

            statement.execute("""
                    CREATE OR REPLACE FUNCTION jdbc_demo_load_test_total_price(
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
                        FROM jdbc_demo_load_products
                        WHERE product_id = p_product_id;

                        IF NOT FOUND THEN
                            RAISE EXCEPTION 'Product % not found', p_product_id
                                USING ERRCODE = 'P0002';
                        END IF;

                        RETURN ROUND(v_price * (1 + p_tax_rate), 2);
                    END;
                    $$
                    """);

            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO jdbc_demo_load_products
                        (product_id, product_name, base_price)
                    VALUES (?, ?, ?)
                    ON CONFLICT (product_id) DO UPDATE
                    SET product_name = EXCLUDED.product_name,
                        base_price = EXCLUDED.base_price
                    """)) {
                insert.setInt(1, PRODUCT_ID);
                insert.setString(2, "Load Test Product");
                insert.setBigDecimal(3, new BigDecimal("1200.00"));
                insert.executeUpdate();
            }
        }
    }

    private static List<Long> runWorker(int workerId,
                                        CountDownLatch ready,
                                        CountDownLatch start) throws Exception {
        List<Long> latencies = new ArrayList<>();
        ready.countDown();
        start.await();

        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
             PreparedStatement statement =
                     connection.prepareStatement(FUNCTION_SQL)) {

            statement.setInt(1, PRODUCT_ID);
            statement.setBigDecimal(2, new BigDecimal("0.18"));

            for (int i = 0; i < CALLS_PER_THREAD; i++) {
                long callStart = System.nanoTime();

                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next()
                            || resultSet.getBigDecimal(1) == null) {
                        throw new SQLException("Function returned no value.");
                    }
                }

                latencies.add(System.nanoTime() - callStart);
            }
        }

        return latencies;
    }

    private static void printReport(int attempted, int successful, int failed,
                                    long elapsedNanos, List<Long> latencies) {
        double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
        double throughput = elapsedSeconds == 0
                ? 0 : successful / elapsedSeconds;

        System.out.println("\n========== LOAD TEST REPORT ==========");
        System.out.println("Attempted calls: " + attempted);
        System.out.println("Successful calls: " + successful);
        System.out.println("Failed calls: " + failed);
        System.out.printf("Elapsed time: %.3f seconds%n", elapsedSeconds);
        System.out.printf("Throughput: %.2f successful calls/second%n", throughput);

        if (latencies.isEmpty()) {
            System.out.println("No successful latency samples.");
            return;
        }

        Collections.sort(latencies);
        long totalLatency = 0;
        for (long latency : latencies) {
            totalLatency += latency;
        }

        double averageMicros =
                totalLatency / (double) latencies.size() / 1_000.0;
        double minMicros = latencies.get(0) / 1_000.0;
        double maxMicros =
                latencies.get(latencies.size() - 1) / 1_000.0;
        int p95Index = (int) Math.ceil(latencies.size() * 0.95) - 1;
        double p95Micros = latencies.get(Math.max(0, p95Index)) / 1_000.0;

        System.out.printf("Average latency: %.2f microseconds%n", averageMicros);
        System.out.printf("Minimum latency: %.2f microseconds%n", minMicros);
        System.out.printf("Maximum latency: %.2f microseconds%n", maxMicros);
        System.out.printf("Approx. p95 latency: %.2f microseconds%n", p95Micros);
        System.out.println("======================================");
    }
}
