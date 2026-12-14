/*
 * Program 187: JDBC Function Connection Pool Configuration Comparison Demo
 *
 * Dependencies (Maven):
 *   com.zaxxer:HikariCP
 *   org.postgresql:postgresql
 *
 * Environment variables:
 *   DB_URL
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
 * This program compares several HikariCP maximum-pool-size configurations
 * against the same concurrent workload. Each configuration gets a fresh pool.
 *
 * Metrics:
 *   - Successful and failed calls
 *   - Elapsed time and successful calls per second
 *   - Average and P95 call latency
 *
 * Run under stable database conditions. The best pool size depends on database
 * capacity, query cost, application concurrency, and other workloads. This
 * simple experiment is educational, not a production tuning recommendation.
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

public class JDBCFunctionConnectionPoolConfigurationComparisonDemo {

    private static final int[] POOL_SIZES = {2, 4, 8};
    private static final int WORKER_COUNT = 8;
    private static final int CALLS_PER_WORKER = 40;
    private static final int WARMUP_CALLS = 5;

    public static void main(String[] args) {
        String jdbcUrl = System.getenv("DB_URL");
        String username = System.getenv("DB_USER");
        String password = System.getenv("DB_PASSWORD");

        if (isBlank(jdbcUrl) || isBlank(username) || password == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD before running.");
            return;
        }

        List<BenchmarkResult> results = new ArrayList<>();

        System.out.println("JDBC CONNECTION POOL CONFIGURATION COMPARISON");
        System.out.println("Workers: " + WORKER_COUNT
                + " | Calls per worker: " + CALLS_PER_WORKER);

        for (int poolSize : POOL_SIZES) {
            System.out.println("\nTesting maximum pool size: " + poolSize);

            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(jdbcUrl);
            config.setUsername(username);
            config.setPassword(password);
            config.setPoolName("ComparisonPool-" + poolSize);
            config.setMaximumPoolSize(poolSize);
            config.setMinimumIdle(Math.min(1, poolSize));
            config.setConnectionTimeout(5000);
            config.setValidationTimeout(2000);

            try (HikariDataSource dataSource = new HikariDataSource(config)) {
                for (int i = 0; i < WARMUP_CALLS; i++) {
                    callFunction(dataSource, i);
                }

                BenchmarkResult result = runBenchmark(dataSource, poolSize);
                results.add(result);
                printResult(result);
            } catch (SQLException e) {
                System.err.println("Configuration " + poolSize
                        + " failed: " + e.getMessage());
            }
        }

        printComparison(results);
    }

    private static BenchmarkResult runBenchmark(HikariDataSource dataSource,
                                                int poolSize) {
        int expectedCalls = WORKER_COUNT * CALLS_PER_WORKER;
        long[] latencies = new long[expectedCalls];
        LongAdder successful = new LongAdder();
        LongAdder failed = new LongAdder();
        LongAdder totalLatency = new LongAdder();
        java.util.concurrent.atomic.AtomicInteger latencyIndex =
                new java.util.concurrent.atomic.AtomicInteger();

        ExecutorService executor = Executors.newFixedThreadPool(WORKER_COUNT);
        CountDownLatch ready = new CountDownLatch(WORKER_COUNT);
        CountDownLatch start = new CountDownLatch(1);
        long startedAt;

        try {
            for (int worker = 0; worker < WORKER_COUNT; worker++) {
                final int workerId = worker;
                executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();

                        for (int call = 0; call < CALLS_PER_WORKER; call++) {
                            int input = workerId * CALLS_PER_WORKER + call;
                            long callStarted = System.nanoTime();

                            try {
                                callFunction(dataSource, input);
                                successful.increment();
                            } catch (SQLException e) {
                                failed.increment();
                                System.err.println("Database call failed: " + e.getMessage());
                            } finally {
                                long elapsed = System.nanoTime() - callStarted;
                                totalLatency.add(elapsed);
                                int index = latencyIndex.getAndIncrement();
                                if (index < latencies.length) {
                                    latencies[index] = elapsed;
                                }
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }

            if (!ready.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Workers did not become ready.");
            }

            startedAt = System.nanoTime();
            start.countDown();
            executor.shutdown();

            if (!executor.awaitTermination(5, TimeUnit.MINUTES)) {
                executor.shutdownNow();
                throw new IllegalStateException("Benchmark timed out.");
            }
        } catch (InterruptedException e) {
            start.countDown();
            executor.shutdownNow();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Benchmark interrupted.", e);
        } finally {
            if (!executor.isTerminated()) {
                executor.shutdownNow();
            }
        }

        long duration = System.nanoTime() - startedAt;
        int recorded = Math.min(latencyIndex.get(), latencies.length);
        long[] sorted = Arrays.copyOf(latencies, recorded);
        Arrays.sort(sorted);

        return new BenchmarkResult(poolSize, successful.sum(), failed.sum(),
                totalLatency.sum(), duration, sorted);
    }

    private static int callFunction(HikariDataSource dataSource, int input)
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

    private static void printResult(BenchmarkResult result) {
        long total = result.successful + result.failed;
        double seconds = result.durationNanos / 1_000_000_000.0;
        double throughput = seconds > 0 ? result.successful / seconds : 0;
        double averageMs = total > 0
                ? result.totalLatencyNanos / (double) total / 1_000_000.0 : 0;
        double p95Ms = percentile(result.latencies, 95) / 1_000_000.0;

        System.out.printf("Pool=%d | success=%d | failed=%d | time=%.3fs"
                        + " | throughput=%.2f calls/s | avg=%.3fms | p95=%.3fms%n",
                result.poolSize, result.successful, result.failed, seconds,
                throughput, averageMs, p95Ms);
    }

    private static void printComparison(List<BenchmarkResult> results) {
        System.out.println("\n================ COMPARISON SUMMARY ================");
        System.out.printf("%-10s %-12s %-12s %-14s %-12s%n",
                "Pool size", "Success", "Failures", "Calls/sec", "P95 (ms)");

        BenchmarkResult best = null;
        for (BenchmarkResult result : results) {
            double seconds = result.durationNanos / 1_000_000_000.0;
            double throughput = seconds > 0 ? result.successful / seconds : 0;
            double p95 = percentile(result.latencies, 95) / 1_000_000.0;

            System.out.printf("%-10d %-12d %-12d %-14.2f %-12.3f%n",
                    result.poolSize, result.successful, result.failed, throughput, p95);

            if (result.failed == 0
                    && (best == null || throughput >
                    best.successful / (best.durationNanos / 1_000_000_000.0))) {
                best = result;
            }
        }

        if (best != null) {
            System.out.println("\nHighest measured throughput with no failed calls: "
                    + "pool size " + best.poolSize);
        } else {
            System.out.println("\nNo configuration completed without failed calls.");
        }
        System.out.println("Treat this as a result for this workload, not a universal optimum.");
        System.out.println("=====================================================");
    }

    private static long percentile(long[] sorted, int percentile) {
        if (sorted.length == 0) {
            return 0;
        }
        int index = (int) Math.ceil(percentile / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))];
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static class BenchmarkResult {
        private final int poolSize;
        private final long successful;
        private final long failed;
        private final long totalLatencyNanos;
        private final long durationNanos;
        private final long[] latencies;

        private BenchmarkResult(int poolSize, long successful, long failed,
                                long totalLatencyNanos, long durationNanos,
                                long[] latencies) {
            this.poolSize = poolSize;
            this.successful = successful;
            this.failed = failed;
            this.totalLatencyNanos = totalLatencyNanos;
            this.durationNanos = durationNanos;
            this.latencies = latencies;
        }
    }
}
