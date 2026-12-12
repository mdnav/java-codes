/*
 * Program 173: JDBCFunctionPerformanceBenchmarkDemo
 *
 * Compares two ways to calculate a product's price including tax:
 *   A. A direct parameterized SQL query.
 *   B. A PostgreSQL stored function called through JDBC.
 *
 * The program warms up both paths, runs repeated measurements, checks
 * that the results match, and reports total and average elapsed time.
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - PostgreSQL JDBC driver: org.postgresql:postgresql
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Benchmark caveats:
 *   - This is a simple microbenchmark, not a rigorous performance study.
 *   - Results depend on network latency, database cache, server load,
 *     query planning, JVM warm-up, and connection reuse.
 *   - Both approaches use the same connection and parameterized SQL.
 */

import java.math.BigDecimal;
import java.sql.*;

public class JDBCFunctionPerformanceBenchmarkDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final int PRODUCT_ID = 1;
    private static final BigDecimal TAX_RATE = new BigDecimal("0.18");
    private static final int WARMUP_ITERATIONS = 500;
    private static final int MEASUREMENT_ITERATIONS = 5000;

    private static final String DIRECT_SQL = """
            SELECT ROUND(base_price * (1 + CAST(? AS NUMERIC)), 2)
            FROM jdbc_demo_benchmark_products
            WHERE product_id = ?
            """;

    private static final String FUNCTION_SQL =
            "SELECT jdbc_demo_benchmark_total_price(?, ?)";

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            setupDatabase(connection);

            System.out.println("Warming up both execution paths...");
            runWarmup(connection);

            System.out.println("\nRunning benchmark...");
            BenchmarkResult direct = benchmarkDirectQuery(connection);
            BenchmarkResult function = benchmarkStoredFunction(connection);

            printResults("Direct SQL query", direct);
            printResults("Stored function", function);

            compareResults(direct.lastValue, function.lastValue);
            compareTimings(direct.totalNanos, function.totalNanos);

        } catch (SQLException exception) {
            System.err.println("Benchmark failed: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void setupDatabase(Connection connection)
            throws SQLException {
        String tableSql = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_benchmark_products (
                    product_id INTEGER PRIMARY KEY,
                    product_name VARCHAR(100) NOT NULL,
                    base_price NUMERIC(12, 2) NOT NULL
                        CHECK (base_price >= 0)
                )
                """;

        String functionSql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_benchmark_total_price(
                    p_product_id INTEGER,
                    p_tax_rate NUMERIC
                )
                RETURNS NUMERIC(12, 2)
                LANGUAGE SQL
                STABLE
                AS $$
                    SELECT ROUND(base_price * (1 + p_tax_rate), 2)
                    FROM jdbc_demo_benchmark_products
                    WHERE product_id = p_product_id
                $$
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(tableSql);
            statement.execute(functionSql);
        }

        String seedSql = """
                INSERT INTO jdbc_demo_benchmark_products
                    (product_id, product_name, base_price)
                VALUES (?, ?, ?)
                ON CONFLICT (product_id) DO UPDATE
                SET product_name = EXCLUDED.product_name,
                    base_price = EXCLUDED.base_price
                """;

        try (PreparedStatement statement = connection.prepareStatement(seedSql)) {
            statement.setInt(1, PRODUCT_ID);
            statement.setString(2, "Benchmark Product");
            statement.setBigDecimal(3, new BigDecimal("12500.00"));
            statement.executeUpdate();
        }
    }

    private static void runWarmup(Connection connection) throws SQLException {
        for (int i = 0; i < WARMUP_ITERATIONS; i++) {
            executeDirectQuery(connection);
            executeStoredFunction(connection);
        }
    }

    private static BenchmarkResult benchmarkDirectQuery(Connection connection)
            throws SQLException {
        long start = System.nanoTime();
        BigDecimal lastValue = null;

        for (int i = 0; i < MEASUREMENT_ITERATIONS; i++) {
            lastValue = executeDirectQuery(connection);
        }

        return new BenchmarkResult(
                System.nanoTime() - start,
                MEASUREMENT_ITERATIONS,
                lastValue);
    }

    private static BenchmarkResult benchmarkStoredFunction(Connection connection)
            throws SQLException {
        long start = System.nanoTime();
        BigDecimal lastValue = null;

        for (int i = 0; i < MEASUREMENT_ITERATIONS; i++) {
            lastValue = executeStoredFunction(connection);
        }

        return new BenchmarkResult(
                System.nanoTime() - start,
                MEASUREMENT_ITERATIONS,
                lastValue);
    }

    private static BigDecimal executeDirectQuery(Connection connection)
            throws SQLException {
        try (PreparedStatement statement =
                     connection.prepareStatement(DIRECT_SQL)) {
            statement.setBigDecimal(1, TAX_RATE);
            statement.setInt(2, PRODUCT_ID);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("Product not found.");
                }
                return resultSet.getBigDecimal(1);
            }
        }
    }

    private static BigDecimal executeStoredFunction(Connection connection)
            throws SQLException {
        try (PreparedStatement statement =
                     connection.prepareStatement(FUNCTION_SQL)) {
            statement.setInt(1, PRODUCT_ID);
            statement.setBigDecimal(2, TAX_RATE);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("Function returned no row.");
                }
                return resultSet.getBigDecimal(1);
            }
        }
    }

    private static void printResults(String label, BenchmarkResult result) {
        double totalMillis = result.totalNanos / 1_000_000.0;
        double averageMicros =
                result.totalNanos / (double) result.iterations / 1_000.0;

        System.out.println("\n" + label);
        System.out.printf("Iterations: %d%n", result.iterations);
        System.out.printf("Total time: %.3f ms%n", totalMillis);
        System.out.printf("Average time: %.3f microseconds/call%n", averageMicros);
        System.out.println("Last result: " + result.lastValue);
    }

    private static void compareResults(BigDecimal direct, BigDecimal function) {
        if (direct == null || function == null
                || direct.compareTo(function) != 0) {
            throw new IllegalStateException(
                    "The direct query and stored function returned different values.");
        }

        System.out.println("\nCorrectness check: both approaches returned "
                + direct + ".");
    }

    private static void compareTimings(long directNanos, long functionNanos) {
        System.out.println("\nTiming comparison:");
        if (directNanos < functionNanos) {
            System.out.println("Direct SQL took less time in this run.");
        } else if (functionNanos < directNanos) {
            System.out.println("Stored function took less time in this run.");
        } else {
            System.out.println("Both approaches took the same measured time.");
        }
        System.out.println("This single run does not establish a general performance winner.");
    }

    private static class BenchmarkResult {
        private final long totalNanos;
        private final int iterations;
        private final BigDecimal lastValue;

        private BenchmarkResult(long totalNanos, int iterations,
                                BigDecimal lastValue) {
            this.totalNanos = totalNanos;
            this.iterations = iterations;
            this.lastValue = lastValue;
        }
    }
}
