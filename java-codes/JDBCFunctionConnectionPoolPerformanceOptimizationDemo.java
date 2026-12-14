/*
 * Program 186: JDBC Function Connection Pool Performance Optimization Demo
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
 * Demonstrates a repeatable workload for comparing connection-pool settings:
 *   - Configurable pool size and worker count.
 *   - Bounded connection acquisition timeout.
 *   - Warm-up calls excluded from measured results.
 *   - Throughput and average / p95 / maximum latency.
 *
 * Run the program more than once with different POOL_SIZE and WORKER_COUNT
 * values. There is no universally optimal pool size; measure under the
 * expected workload and database capacity.
 *
 * Optional environment variables:
 *   POOL_SIZE       (default: 5)
 *   WORKER_COUNT    (default: 8)
 *   CALLS_PER_WORKER (default: 50)
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public class JDBCFunctionConnectionPoolPerformanceOptimizationDemo {

    private static final int WARMUP_CALLS = 10;

    public static void main(String[] args) {
        String jdbcUrl = System.getenv("DB_URL");
        String username = System.getenv("DB_USER");
        String password = System.getenv("DB_PASSWORD");

        if (isBlank(jdbcUrl) || isBlank(username) || password == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD before running.");
            return;
        }

        int poolSize = readPositiveInt("POOL_SIZE", 5);
        int workerCount = readPositiveInt("WORKER_COUNT", 8);
        int callsPerWorker = readPositiveInt("CALLS_PER_WORKER", 50);

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setPoolName("PerformanceOptimizationPool");
        config.setMaximumPoolSize(poolSize);
        config.setMinimumIdle(Math.min(2, poolSize));
        config.setConnectionTimeout(3000);
        config.setValidationTimeout(2000);

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            System.out.println("Pool size: " + poolSize);
            System.out.println("Worker count: " + workerCount);
            System.out.println("Calls per worker: " + callsPerWorker);

            // Warm the pool and database before collecting measurements.
            for (int i = 0; i < WARMUP_CALLS; i++) {
                callFunction(dataSource, i);
            }

            Benchmark benchmark = runBenchmark(
                    dataSource, workerCount, callsPerWorker);

            printResults(benchmark, workerCount, callsPerWorker, poolSize);
        } catch (SQLException e) {
            System.err.println("Database or pool error: " + e.getMessage());
        }
    }

    private static Benchmark runBenchmark(HikariDataSource dataSource,
                                          int workerCount,
                                          int callsPerWorker) {
        int totalCalls = workerCount * callsPerWorker;
        long[] latencies = new long[totalCalls];
        AtomicLong latencyIndex = new AtomicLong();
        LongAdder successfulCalls = new LongAdder();
        LongAdder failedCalls = new LongAdder();
        LongAdder totalLatencyNanos = new LongAdder();

        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        CountDownLatch ready = new CountDownLatch(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        long benchmarkStart = System.nanoTime();

        try {
            for (int worker = 0; worker < workerCount; worker++) {
                final int workerId = worker;
                executor.submit(() -> {
                    ready.countDown();

                    try {
                        start.await();

                        for (int call = 0; call < callsPerWorker; call++) {
                            int input = workerId * callsPerWorker + call;
                            long callStart = System.nanoTime();

                            try {
                                callFunction(dataSource, input);
                                successfulCalls.increment();
                            } catch (SQLException e) {
                                failedCalls.increment();
                                System.err.println("Call failed: " + e.getMessage());
                            } finally {
                                long elapsed = System.nanoTime() - callStart;
                                totalLatencyNanos.add(elapsed);

                                long index = latencyIndex.getAndIncrement();
                                if (index < latencies.length) {
                                    latencies[(int) index] = elapsed;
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

            benchmarkStart = System.nanoTime();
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

        long durationNanos = System.nanoTime() - benchmarkStart;
        int measured = (int) Math.min(latencyIndex.get(), latencies.length);
        long[] measuredLatencies = Arrays.copyOf(latencies, measured);
        Arrays.sort(measuredLatencies);

        return new Benchmark(
                successfulCalls.sum(),
                failedCalls.sum(),
                totalLatencyNanos.sum(),
                durationNanos,
                measuredLatencies
        );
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

    private static void printResults(Benchmark result,
                                     int workers,
                                     int callsPerWorker,
                                     int poolSize) {
        long totalCalls = result.successful + result.failed;
        double seconds = result.durationNanos / 1_000_000_000.0;
        double throughput = seconds > 0 ? result.successful / seconds : 0;
        double averageMs = totalCalls > 0
                ? result.totalLatencyNanos / (double) totalCalls / 1_000_000.0
                : 0;

        System.out.println("\n========== BENCHMARK RESULTS ==========");
        System.out.println("Pool size             : " + poolSize);
        System.out.println("Worker threads        : " + workers);
        System.out.println("Calls per worker      : " + callsPerWorker);
        System.out.println("Successful calls      : " + result.successful);
        System.out.println("Failed calls          : " + result.failed);
        System.out.printf("Elapsed time          : %.3f seconds%n", seconds);
        System.out.printf("Throughput            : %.2f successful calls/sec%n", throughput);
        System.out.printf("Average latency       : %.3f ms%n", averageMs);
        System.out.printf("P95 latency            : %.3f ms%n",
                percentile(result.latencies, 95) / 1_000_000.0);
        System.out.printf("Maximum latency       : %.3f ms%n",
                result.latencies.length == 0 ? 0
                        : result.latencies[result.latencies.length - 1] / 1_000_000.0);
        System.out.println("=======================================");
        System.out.println("Compare runs under the same workload and database conditions.");
    }

    private static long percentile(long[] sortedValues, int percentile) {
        if (sortedValues.length == 0) {
            return 0;
        }
        int index = (int) Math.ceil(percentile / 100.0 * sortedValues.length) - 1;
        return sortedValues[Math.max(0, Math.min(index, sortedValues.length - 1))];
    }

    private static int readPositiveInt(String name, int defaultValue) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            if (parsed > 0) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // Use the documented default for invalid configuration.
        }
        System.err.println("Invalid " + name + "; using default " + defaultValue);
        return defaultValue;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static class Benchmark {
        private final long successful;
        private final long failed;
        private final long totalLatencyNanos;
        private final long durationNanos;
        private final long[] latencies;

        private Benchmark(long successful, long failed, long totalLatencyNanos,
                          long durationNanos, long[] latencies) {
            this.successful = successful;
            this.failed = failed;
            this.totalLatencyNanos = totalLatencyNanos;
            this.durationNanos = durationNanos;
            this.latencies = latencies;
        }
    }
}
