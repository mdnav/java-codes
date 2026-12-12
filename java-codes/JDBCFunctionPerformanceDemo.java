import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Compares repeated calculations performed by a PostgreSQL stored function
 * with equivalent calculations performed in Java.
 *
 * Both approaches read the same input values from the database. The function
 * approach invokes the function once per row; the Java approach fetches the
 * values and calculates locally. This illustrates database round trips and
 * execution placement, not a universal benchmark of stored functions.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Optional: set JDBC_BENCHMARK_ITERATIONS (default: 100).
 */
public class JDBCFunctionPerformanceDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");
    private static final int ITERATIONS =
            positiveInt("JDBC_BENCHMARK_ITERATIONS", 100);

    private static final String TABLE_NAME = "jdbc_function_perf_demo";
    private static final String FUNCTION_NAME = "jdbc_demo_calculate_total";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedTable(connection);
            createFunction(connection);

            // Warm up the driver, database, and JVM before timing.
            runFunctionApproach(connection);
            runJavaApproach(connection);

            long functionNanos = measureFunctionApproach(connection);
            long javaNanos = measureJavaApproach(connection);

            System.out.println("\n=== Illustrative timing results ===");
            printTiming("Stored-function approach", functionNanos);
            printTiming("Java calculation approach", javaNanos);

            if (javaNanos > 0) {
                System.out.printf("Function / Java elapsed-time ratio: %.2fx%n",
                        (double) functionNanos / javaNanos);
            }

            System.out.println("\nIterations per approach: " + ITERATIONS);
            System.out.println("Rows processed per iteration: " + countRows(connection));

        } catch (SQLException e) {
            System.err.println("Benchmark failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createAndSeedTable(Connection connection)
            throws SQLException {
        String createSql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "id INTEGER PRIMARY KEY, "
                + "unit_price NUMERIC(12, 2) NOT NULL, "
                + "quantity INTEGER NOT NULL CHECK (quantity >= 0)"
                + ")";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(createSql);
            statement.executeUpdate("DELETE FROM " + TABLE_NAME);

            String insertSql = "INSERT INTO " + TABLE_NAME
                    + " (id, unit_price, quantity) VALUES (?, ?, ?)";

            try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
                for (int i = 1; i <= 100; i++) {
                    insert.setInt(1, i);
                    insert.setBigDecimal(2,
                            new BigDecimal("10.25").add(new BigDecimal(i)));
                    insert.setInt(3, (i % 10) + 1);
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        }
    }

    private static void createFunction(Connection connection) throws SQLException {
        String sql = "CREATE OR REPLACE FUNCTION " + FUNCTION_NAME
                + "(p_price NUMERIC, p_quantity INTEGER) "
                + "RETURNS NUMERIC LANGUAGE SQL IMMUTABLE AS $$ "
                + "SELECT p_price * p_quantity $$";

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long measureFunctionApproach(Connection connection)
            throws SQLException {
        long start = System.nanoTime();
        for (int i = 0; i < ITERATIONS; i++) {
            runFunctionApproach(connection);
        }
        return System.nanoTime() - start;
    }

    private static long measureJavaApproach(Connection connection)
            throws SQLException {
        long start = System.nanoTime();
        for (int i = 0; i < ITERATIONS; i++) {
            runJavaApproach(connection);
        }
        return System.nanoTime() - start;
    }

    private static BigDecimal runFunctionApproach(Connection connection)
            throws SQLException {
        String sql = "SELECT COALESCE(SUM(" + FUNCTION_NAME
                + "(unit_price, quantity)), 0) FROM " + TABLE_NAME;

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            resultSet.next();
            return resultSet.getBigDecimal(1);
        }
    }

    private static BigDecimal runJavaApproach(Connection connection)
            throws SQLException {
        String sql = "SELECT unit_price, quantity FROM " + TABLE_NAME;
        BigDecimal total = BigDecimal.ZERO;

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                BigDecimal price = resultSet.getBigDecimal("unit_price");
                int quantity = resultSet.getInt("quantity");
                total = total.add(price.multiply(BigDecimal.valueOf(quantity)));
            }
        }

        return total;
    }

    private static int countRows(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "SELECT COUNT(*) FROM " + TABLE_NAME)) {
            resultSet.next();
            return resultSet.getInt(1);
        }
    }

    private static void printTiming(String label, long elapsedNanos) {
        double totalMs = elapsedNanos / 1_000_000.0;
        System.out.printf("%s: %.2f ms total (%.3f ms/iteration)%n",
                label, totalMs, totalMs / ITERATIONS);
    }

    private static int positiveInt(String name, int defaultValue) {
        String value = setting(name, String.valueOf(defaultValue));
        int parsed = Integer.parseInt(value);
        if (parsed <= 0) {
            throw new IllegalArgumentException(name + " must be greater than zero.");
        }
        return parsed;
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Increase JDBC_BENCHMARK_ITERATIONS and compare repeated runs.
 * 2. Increase the number of sample rows and observe how result transfer affects
 *    the Java-side calculation.
 * 3. Try a more complex calculation in both implementations.
 * 4. Verify that both approaches return the same total before comparing time.
 *
 * Notes:
 * - This is a teaching benchmark, not a rigorous performance test.
 * - The function approach calculates inside PostgreSQL and returns one value.
 * - The Java approach transfers every input row to the client before calculating.
 * - Network latency, query planning, caching, JVM warm-up, and database load
 *   affect the timings.
 * - For production decisions, benchmark representative workloads and consider
 *   set-based SQL, indexing, data volume, and application architecture.
 */
