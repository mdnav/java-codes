/*
 * Program 175: JDBCFunctionStressTestingDemo
 *
 * Runs a bounded-duration, concurrent stress test against a PostgreSQL
 * stored function. Each worker owns one JDBC connection and repeatedly
 * invokes the function until the test duration expires.
 *
 * Reports:
 *   - Attempts, successes, and failures
 *   - Calls per second
 *   - Average and approximate p95 latency
 *   - SQLState values observed for failed calls
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - PostgreSQL JDBC driver: org.postgresql:postgresql
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Safety:
 *   - Run only against a database you own or are authorized to test.
 *   - Start with a low worker count and a short duration.
 *   - This demo creates a read-only function workload, but still consumes
 *     database connections and CPU. Do not run against production systems.
 */

import java.math.BigDecimal;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

public class JDBCFunctionStressTestingDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final int WORKER_COUNT = 4;
    private static final int TEST_DURATION_SECONDS = 15;
    private static final int QUERY_TIMEOUT_SECONDS = 5;

    private static final int PRODUCT_ID = 1;
    private static final BigDecimal TAX_RATE = new BigDecimal("0.18");

    private static final String FUNCTION_SQL =
            "SELECT jdbc_demo_stress_total_price(?, ?)";

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        ExecutorService executor = Executors.newFixedThreadPool(WORKER_COUNT);
        CountDownLatch ready = new CountDownLatch(WORKER_COUNT);
        CountDownLatch start = new CountDownLatch(1);
        AtomicLong attempts = new AtomicLong();
        AtomicLong successes = new AtomicLong();
        AtomicLong failures = new AtomicLong();
        ConcurrentLinkedQueue<Long> latencySamples =
                new ConcurrentLinkedQueue<>();
        ConcurrentHashMap<String, AtomicLong> failuresBySqlState =
                new ConcurrentHashMap<>();

        try {
            setupDatabase();

            List<Future<?>> workers = new ArrayList<>();
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(TEST_DURATION_SECONDS);

            for (int i = 0; i < WORKER_COUNT; i++) {
                int workerId = i + 1;
                workers.add(executor.submit(() -> runWorker(
                        workerId, ready, start, deadline,
                        attempts, successes, failures,
                        latencySamples, failuresBySqlState)));
            }

            ready.await();
            long actualStart = System.nanoTime();
            System.out.printf(
                    "Starting stress test: workers=%d, duration=%d seconds%n",
                    WORKER_COUNT, TEST_DURATION_SECONDS);
            start.countDown();

            for (Future<?> worker : workers) {
                try {
                    worker.get(TEST_DURATION_SECONDS + 15L, TimeUnit.SECONDS);
                } catch (ExecutionException exception) {
                    System.err.println("Worker error: "
                            + exception.getCause().getMessage());
                } catch (TimeoutException exception) {
                    System.err.println("A worker did not finish before the timeout.");
                    worker.cancel(true);
                }
            }

            long elapsedNanos = System.nanoTime() - actualStart;
            printReport(attempts.get(), successes.get(), failures.get(),
                    elapsedNanos, latencySamples, failuresBySqlState);

        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.err.println("Stress test interrupted.");
        } catch (SQLException exception) {
            System.err.println("Database setup failed: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        } finally {
            start.countDown();
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    System.err.println("Some worker threads did not terminate promptly.");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void setupDatabase() throws SQLException {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
             Statement statement = connection.createStatement()) {

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS jdbc_demo_stress_products (
                        product_id INTEGER PRIMARY KEY,
                        product_name VARCHAR(100) NOT NULL,
                        base_price NUMERIC(12, 2) NOT NULL
                            CHECK (base_price >= 0)
                    )
                    """);

            statement.execute("""
                    INSERT INTO jdbc_demo_stress_products
                        (product_id, product_name, base_price)
                    VALUES (1, 'Stress Test Product', 1200.00)
                    ON CONFLICT (product_id) DO UPDATE
                    SET product_name = EXCLUDED.product_name,
                        base_price = EXCLUDED.base_price
                    """);

            statement.execute("""
                    CREATE OR REPLACE FUNCTION jdbc_demo_stress_total_price(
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
                        FROM jdbc_demo_stress_products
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

    private static void runWorker(
            int workerId,
            CountDownLatch ready,
            CountDownLatch start,
            long deadline,
            AtomicLong attempts,
            AtomicLong successes,
            AtomicLong failures,
            ConcurrentLinkedQueue<Long> latencySamples,
            ConcurrentHashMap<String, AtomicLong> failuresBySqlState) {

        ready.countDown();

        try {
            start.await();

            try (Connection connection =
                         DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
                 PreparedStatement statement =
                         connection.prepareStatement(FUNCTION_SQL)) {

                statement.setInt(1, PRODUCT_ID);
                statement.setBigDecimal(2, TAX_RATE);
                statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);

                while (!Thread.currentThread().isInterrupted()
                        && System.nanoTime() < deadline) {
                    attempts.incrementAndGet();
                    long callStart = System.nanoTime();

                    try (ResultSet resultSet = statement.executeQuery()) {
                        if (!resultSet.next()
                                || resultSet.getBigDecimal(1) == null) {
                            throw new SQLException("Function returned no result.");
                        }

                        successes.incrementAndGet();
                        latencySamples.add(System.nanoTime() - callStart);

                    } catch (SQLException exception) {
                        failures.incrementAndGet();
                        String state = exception.getSQLState() == null
                                ? "UNKNOWN" : exception.getSQLState();
                        failuresBySqlState
                                .computeIfAbsent(state, key -> new AtomicLong())
                                .incrementAndGet();

                        // Avoid spinning rapidly if the database rejects calls.
                        if (exception.getSQLState() != null
                                && exception.getSQLState().startsWith("08")) {
                            break; // Connection-level failure: stop this worker.
                        }
                    }
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (SQLException exception) {
            failures.incrementAndGet();
            String state = exception.getSQLState() == null
                    ? "UNKNOWN" : exception.getSQLState();
            failuresBySqlState
                    .computeIfAbsent(state, key -> new AtomicLong())
                    .incrementAndGet();
            System.err.println("Worker " + workerId
                    + " could not complete: " + exception.getMessage());
        }
    }

    private static void printReport(
            long attempts,
            long successes,
            long failures,
            long elapsedNanos,
            ConcurrentLinkedQueue<Long> latencySamples,
            ConcurrentHashMap<String, AtomicLong> failuresBySqlState) {

        double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
        double throughput = elapsedSeconds > 0
                ? successes / elapsedSeconds : 0;

        System.out.println("\n========== STRESS TEST REPORT ==========");
        System.out.println("Attempts: " + attempts);
        System.out.println("Successful calls: " + successes);
        System.out.println("Failed calls: " + failures);
        System.out.printf("Elapsed time: %.2f seconds%n", elapsedSeconds);
        System.out.printf("Throughput: %.2f successful calls/second%n", throughput);

        List<Long> sortedLatencies = new ArrayList<>(latencySamples);
        if (!sortedLatencies.isEmpty()) {
            Collections.sort(sortedLatencies);
            long total = 0;
            for (long latency : sortedLatencies) {
                total += latency;
            }

            double averageMicros =
                    total / (double) sortedLatencies.size() / 1_000.0;
            int p95Index = Math.max(0,
                    (int) Math.ceil(sortedLatencies.size() * 0.95) - 1);
            double p95Micros = sortedLatencies.get(p95Index) / 1_000.0;

            System.out.printf("Average latency: %.2f microseconds%n", averageMicros);
            System.out.printf("Approx. p95 latency: %.2f microseconds%n", p95Micros);
        } else {
            System.out.println("No successful latency samples were collected.");
        }

        if (!failuresBySqlState.isEmpty()) {
            System.out.println("\nFailures grouped by SQLState:");
            Map<String, AtomicLong> sorted =
                    new TreeMap<>(failuresBySqlState);
            sorted.forEach((state, count) ->
                    System.out.println(state + ": " + count.get()));
        }

        System.out.println("========================================");
    }
}
