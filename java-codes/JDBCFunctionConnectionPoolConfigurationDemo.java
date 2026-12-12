/*
 * Program 178: JDBCFunctionConnectionPoolConfigurationDemo
 *
 * Demonstrates configurable HikariCP settings for JDBC applications:
 *   - Maximum pool size and minimum idle connections
 *   - Connection acquisition timeout
 *   - Idle timeout and maximum connection lifetime
 *   - Pool name and read-only connection preference
 *   - Leak detection threshold for learning/debugging
 *   - Runtime inspection of selected pool configuration and metrics
 *
 * A PostgreSQL stored function is called using a connection borrowed from
 * the pool. The connection is returned to the pool by try-with-resources.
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
 * Tuning notes:
 *   - Pool size should be chosen based on database capacity and application
 *     concurrency, not simply set equal to the number of application threads.
 *   - Keep maxLifetime below infrastructure connection limits.
 *   - Leak detection is diagnostic; it does not reclaim leaked connections.
 *   - readOnly is a connection hint, not a substitute for database permissions.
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

public class JDBCFunctionConnectionPoolConfigurationDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final int MAX_POOL_SIZE = 4;
    private static final int MINIMUM_IDLE = 1;
    private static final long CONNECTION_TIMEOUT_MS = 10_000;
    private static final long IDLE_TIMEOUT_MS = 60_000;
    private static final long MAX_LIFETIME_MS = 30 * 60 * 1000;
    private static final long LEAK_DETECTION_MS = 5_000;

    private static final String FUNCTION_SQL =
            "SELECT jdbc_demo_pool_config_total(?, ?)";

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        try {
            setupDatabase();

            HikariConfig config = createPoolConfiguration();

            try (HikariDataSource dataSource = new HikariDataSource(config)) {
                System.out.println("HikariCP pool created successfully.");
                printConfiguration(config);
                printPoolMetrics(dataSource);

                System.out.println("\nCalling PostgreSQL stored function...");
                callFunction(dataSource);

                System.out.println("\nPool metrics after the call:");
                printPoolMetrics(dataSource);
            }

            System.out.println("\nConnection pool closed.");

        } catch (SQLException exception) {
            System.err.println("Database operation failed: "
                    + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        } catch (IllegalArgumentException exception) {
            System.err.println("Invalid pool configuration: "
                    + exception.getMessage());
        }
    }

    private static HikariConfig createPoolConfiguration() {
        HikariConfig config = new HikariConfig();

        config.setJdbcUrl(DB_URL);
        config.setUsername(DB_USER);
        config.setPassword(DB_PASSWORD);

        config.setPoolName("JDBCFunctionConfigurationPool");
        config.setMaximumPoolSize(MAX_POOL_SIZE);
        config.setMinimumIdle(MINIMUM_IDLE);
        config.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        config.setIdleTimeout(IDLE_TIMEOUT_MS);
        config.setMaxLifetime(MAX_LIFETIME_MS);
        config.setLeakDetectionThreshold(LEAK_DETECTION_MS);

        // This workload only reads data. The setting is a JDBC connection hint.
        config.setReadOnly(true);

        return config;
    }

    private static void setupDatabase() throws SQLException {
        try (Connection connection =
                     java.sql.DriverManager.getConnection(
                             DB_URL, DB_USER, DB_PASSWORD);
             Statement statement = connection.createStatement()) {

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS jdbc_demo_pool_config_products (
                        product_id INTEGER PRIMARY KEY,
                        product_name VARCHAR(100) NOT NULL,
                        base_price NUMERIC(12, 2) NOT NULL
                            CHECK (base_price >= 0)
                    )
                    """);

            statement.execute("""
                    INSERT INTO jdbc_demo_pool_config_products
                        (product_id, product_name, base_price)
                    VALUES (1, 'Pool Configuration Product', 800.00)
                    ON CONFLICT (product_id) DO UPDATE
                    SET product_name = EXCLUDED.product_name,
                        base_price = EXCLUDED.base_price
                    """);

            statement.execute("""
                    CREATE OR REPLACE FUNCTION jdbc_demo_pool_config_total(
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
                        FROM jdbc_demo_pool_config_products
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

    private static void callFunction(HikariDataSource dataSource)
            throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement =
                     connection.prepareStatement(FUNCTION_SQL)) {

            statement.setInt(1, 1);
            statement.setBigDecimal(2, new BigDecimal("0.18"));

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println("Total price: "
                            + resultSet.getBigDecimal(1));
                } else {
                    throw new SQLException("Stored function returned no row.");
                }
            }
        }
    }

    private static void printConfiguration(HikariConfig config) {
        System.out.println("\nConfigured pool settings:");
        System.out.println("Pool name: " + config.getPoolName());
        System.out.println("Maximum pool size: " + config.getMaximumPoolSize());
        System.out.println("Minimum idle: " + config.getMinimumIdle());
        System.out.println("Connection timeout: "
                + config.getConnectionTimeout() + " ms");
        System.out.println("Idle timeout: " + config.getIdleTimeout() + " ms");
        System.out.println("Maximum lifetime: "
                + config.getMaxLifetime() + " ms");
        System.out.println("Leak detection threshold: "
                + config.getLeakDetectionThreshold() + " ms");
        System.out.println("Read-only preference: " + config.isReadOnly());
    }

    private static void printPoolMetrics(HikariDataSource dataSource) {
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();

        if (pool == null) {
            System.out.println("Pool metrics are not available.");
            return;
        }

        System.out.println("Active connections: " + pool.getActiveConnections());
        System.out.println("Idle connections: " + pool.getIdleConnections());
        System.out.println("Total connections: " + pool.getTotalConnections());
        System.out.println("Threads awaiting connection: "
                + pool.getThreadsAwaitingConnection());
    }
}
