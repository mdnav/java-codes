import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Compares repeated direct JDBC connection creation with borrowing
 * connections from a HikariCP connection pool.
 *
 * This is a simple demonstration, not a rigorous benchmark. Results depend
 * on the database, network, driver, machine, and connection-pool settings.
 *
 * Prerequisites:
 * 1. Add HikariCP and MySQL Connector/J dependencies.
 * 2. Start MySQL and create the college_db database.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Optional:
 *   DB_BENCHMARK_ITERATIONS (default: 20)
 */
public class JDBCConnectionPoolPerformanceDemo {

    private static final String JDBC_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String USERNAME = setting("DB_USER", "root");
    private static final String PASSWORD = setting("DB_PASSWORD", "");
    private static final int ITERATIONS = positiveInt(
            "DB_BENCHMARK_ITERATIONS", 20
    );

    private static final String QUERY = "SELECT 1";

    public static void main(String[] args) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(JDBC_URL);
        config.setUsername(USERNAME);
        config.setPassword(PASSWORD);
        config.setPoolName("PerformanceDemoPool");
        config.setMaximumPoolSize(5);
        config.setMinimumIdle(2);
        config.setConnectionTimeout(10_000);

        System.out.println("JDBC connection performance demonstration");
        System.out.println("Iterations per test: " + ITERATIONS);
        System.out.println("Note: this is an illustrative timing comparison.");

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            // Warm up the pool and driver before collecting measurements.
            runPooledQuery(dataSource);
            runDirectQuery();

            long directNanos = measureDirectConnections();
            long pooledNanos = measurePooledConnections(dataSource);

            printResults("Direct DriverManager connections", directNanos);
            printResults("HikariCP pooled connections", pooledNanos);

            if (pooledNanos > 0) {
                double ratio = (double) directNanos / pooledNanos;
                System.out.printf("Direct / pooled elapsed-time ratio: %.2fx%n", ratio);
            }

        } catch (SQLException e) {
            System.err.println("Benchmark could not complete: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Check the database, credentials, and dependencies.");
        }
    }

    private static long measureDirectConnections() throws SQLException {
        long start = System.nanoTime();

        for (int i = 0; i < ITERATIONS; i++) {
            runDirectQuery();
        }

        return System.nanoTime() - start;
    }

    private static long measurePooledConnections(HikariDataSource dataSource)
            throws SQLException {
        long start = System.nanoTime();

        for (int i = 0; i < ITERATIONS; i++) {
            runPooledQuery(dataSource);
        }

        return System.nanoTime() - start;
    }

    private static void runDirectQuery() throws SQLException {
        try (Connection connection =
                     DriverManager.getConnection(JDBC_URL, USERNAME, PASSWORD)) {
            executeQuery(connection);
        }
    }

    private static void runPooledQuery(HikariDataSource dataSource)
            throws SQLException {
        // Closing this logical connection returns it to the pool.
        try (Connection connection = dataSource.getConnection()) {
            executeQuery(connection);
        }
    }

    private static void executeQuery(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(QUERY);
             ResultSet resultSet = statement.executeQuery()) {
            if (resultSet.next()) {
                resultSet.getInt(1); // Consume the result.
            }
        }
    }

    private static void printResults(String label, long elapsedNanos) {
        double totalMs = elapsedNanos / 1_000_000.0;
        double averageMs = totalMs / ITERATIONS;

        System.out.printf("%n%s%n", label);
        System.out.printf("Total elapsed time: %.2f ms%n", totalMs);
        System.out.printf("Average per operation: %.2f ms%n", averageMs);
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }

    private static int positiveInt(String name, int defaultValue) {
        String configured = setting(name, String.valueOf(defaultValue));
        int value = Integer.parseInt(configured);

        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be greater than zero.");
        }

        return value;
    }
}

/*
 * Benchmarking guidance:
 * - Run several times and compare repeated measurements.
 * - Keep the database and machine conditions consistent.
 * - Increase iterations for more stable measurements.
 * - Separate connection setup cost from query execution cost when analyzing
 *   production workloads.
 * - Use a proper benchmark harness such as JMH for controlled JVM benchmarks.
 * - A pool improves connection reuse; it does not make the SQL query itself faster.
 */
