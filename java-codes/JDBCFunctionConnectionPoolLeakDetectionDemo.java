/*
 * Program 180: JDBCFunctionConnectionPoolLeakDetectionDemo
 *
 * Demonstrates HikariCP's connection leak detection warning.
 *
 * The demo intentionally holds a borrowed connection longer than the
 * configured leak-detection threshold. HikariCP can log a warning and the
 * stack trace showing where the connection was borrowed. The connection is
 * still returned to the pool when it is closed; leak detection does not
 * forcibly reclaim it.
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
 * Run this example in a development environment and inspect the application
 * logs for HikariCP's "apparent connection leak detected" warning.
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
import java.util.concurrent.TimeUnit;

public class JDBCFunctionConnectionPoolLeakDetectionDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final long LEAK_DETECTION_THRESHOLD_MS = 2_000;
    private static final long INTENTIONAL_HOLD_MS = 4_000;

    private static final String FUNCTION_SQL =
            "SELECT jdbc_demo_pool_leak_check(?, ?)";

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
            config.setPoolName("LeakDetectionLearningPool");
            config.setMaximumPoolSize(2);
            config.setMinimumIdle(0);
            config.setConnectionTimeout(5_000);
            config.setLeakDetectionThreshold(
                    LEAK_DETECTION_THRESHOLD_MS);

            try (HikariDataSource dataSource = new HikariDataSource(config)) {
                System.out.println("Leak detection threshold: "
                        + LEAK_DETECTION_THRESHOLD_MS + " ms");
                System.out.println("Intentional connection hold: "
                        + INTENTIONAL_HOLD_MS + " ms");

                demonstrateLongConnectionUsage(dataSource);

                System.out.println("\nConnection has been returned to the pool.");
                printPoolMetrics(dataSource);

                System.out.println("\nCheck application logs for HikariCP leak warnings.");
            }

        } catch (SQLException exception) {
            System.err.println("Database operation failed: "
                    + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.err.println("Demo interrupted.");
        }
    }

    private static void setupDatabase() throws SQLException {
        try (Connection connection =
                     java.sql.DriverManager.getConnection(
                             DB_URL, DB_USER, DB_PASSWORD);
             Statement statement = connection.createStatement()) {

            statement.execute("""
                    CREATE OR REPLACE FUNCTION jdbc_demo_pool_leak_check(
                        p_value INTEGER,
                        p_multiplier NUMERIC
                    )
                    RETURNS NUMERIC
                    LANGUAGE SQL
                    IMMUTABLE
                    AS $$
                        SELECT p_value * p_multiplier
                    $$
                    """);
        }
    }

    private static void demonstrateLongConnectionUsage(
            HikariDataSource dataSource) throws SQLException,
            InterruptedException {

        long borrowStart = System.nanoTime();

        // The connection is deliberately kept open beyond the leak threshold.
        try (Connection connection = dataSource.getConnection()) {
            long acquisitionMillis = TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - borrowStart);

            System.out.println("Connection acquired in "
                    + acquisitionMillis + " ms.");

            try (PreparedStatement statement =
                         connection.prepareStatement(FUNCTION_SQL)) {
                statement.setInt(1, 25);
                statement.setBigDecimal(2, new BigDecimal("4.00"));

                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next()) {
                        System.out.println("Stored function result: "
                                + resultSet.getBigDecimal(1));
                    }
                }
            }

            System.out.println("Holding connection intentionally...");
            Thread.sleep(INTENTIONAL_HOLD_MS);
            System.out.println("Finished intentional hold.");
        }
    }

    private static void printPoolMetrics(HikariDataSource dataSource) {
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();

        if (pool == null) {
            System.out.println("Pool metrics unavailable.");
            return;
        }

        System.out.println("Active connections: "
                + pool.getActiveConnections());
        System.out.println("Idle connections: "
                + pool.getIdleConnections());
        System.out.println("Total connections: "
                + pool.getTotalConnections());
        System.out.println("Threads awaiting connection: "
                + pool.getThreadsAwaitingConnection());
    }
}
