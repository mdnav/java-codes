/*
 * Program 172: JDBCFunctionDeploymentMonitoringDemo
 *
 * Demonstrates basic monitoring of a PostgreSQL stored-function deployment:
 *   - Record deployment events and outcomes in a monitoring table.
 *   - Measure a function call's elapsed time in Java.
 *   - Capture SQLState and error details for failed calls.
 *   - Read recent deployment events for operational inspection.
 *   - Inspect PostgreSQL function metadata and server version.
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - PostgreSQL JDBC driver: org.postgresql:postgresql
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * This is a learning example, not a full observability platform. For
 * production, avoid storing secrets or sensitive SQL parameters in logs,
 * apply retention/access controls, and integrate metrics and tracing tools.
 */

import java.math.BigDecimal;
import java.sql.*;

public class JDBCFunctionDeploymentMonitoringDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final String FUNCTION_NAME =
            "jdbc_demo_monitored_total_price";

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createMonitoringObjects(connection);
            seedProduct(connection);
            deployFunction(connection);

            System.out.println("Database diagnostics:");
            showDatabaseDiagnostics(connection);

            System.out.println("\nMonitoring successful function call:");
            monitorFunctionCall(connection, 1, new BigDecimal("0.18"));

            System.out.println("\nMonitoring a call that should fail:");
            monitorFunctionCall(connection, 999, new BigDecimal("0.18"));

            System.out.println("\nRecent deployment/function events:");
            showRecentEvents(connection);

        } catch (SQLException exception) {
            System.err.println("Monitoring setup failed: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void createMonitoringObjects(Connection connection)
            throws SQLException {
        String productsSql = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_monitor_products (
                    product_id INTEGER PRIMARY KEY,
                    product_name VARCHAR(100) NOT NULL,
                    base_price NUMERIC(12, 2) NOT NULL
                        CHECK (base_price >= 0)
                )
                """;

        String eventsSql = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_function_monitor_events (
                    event_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    event_type VARCHAR(40) NOT NULL,
                    function_name VARCHAR(150) NOT NULL,
                    outcome VARCHAR(20) NOT NULL,
                    elapsed_millis BIGINT,
                    sql_state VARCHAR(10),
                    details TEXT,
                    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(productsSql);
            statement.execute(eventsSql);
        }
    }

    private static void seedProduct(Connection connection) throws SQLException {
        String sql = """
                INSERT INTO jdbc_demo_monitor_products
                    (product_id, product_name, base_price)
                VALUES (1, 'Webcam', 2500.00)
                ON CONFLICT (product_id) DO UPDATE
                SET product_name = EXCLUDED.product_name,
                    base_price = EXCLUDED.base_price
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void deployFunction(Connection connection)
            throws SQLException {
        String sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_monitored_total_price(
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
                    FROM jdbc_demo_monitor_products
                    WHERE product_id = p_product_id;

                    IF NOT FOUND THEN
                        RAISE EXCEPTION 'Product % not found', p_product_id
                            USING ERRCODE = 'P0002';
                    END IF;

                    RETURN ROUND(v_price * (1 + p_tax_rate), 2);
                END;
                $$
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }

        recordEvent(connection, "DEPLOYMENT", FUNCTION_NAME,
                "SUCCESS", null, null, "CREATE OR REPLACE completed");
    }

    private static void monitorFunctionCall(Connection connection,
                                             int productId,
                                             BigDecimal taxRate) {
        long startNanos = System.nanoTime();

        try {
            BigDecimal result = callFunction(connection, productId, taxRate);
            long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000;

            System.out.println("Result: " + result);
            System.out.println("Elapsed time: " + elapsedMillis + " ms");

            recordEvent(connection, "FUNCTION_CALL", FUNCTION_NAME,
                    "SUCCESS", elapsedMillis, null,
                    "Function call completed for product " + productId);

        } catch (SQLException exception) {
            long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000;

            System.out.println("Call failed: " + exception.getMessage());
            System.out.println("SQLState: " + exception.getSQLState());
            System.out.println("Elapsed time: " + elapsedMillis + " ms");

            try {
                recordEvent(connection, "FUNCTION_CALL", FUNCTION_NAME,
                        "FAILURE", elapsedMillis, exception.getSQLState(),
                        "Function call failed for product " + productId);
            } catch (SQLException loggingException) {
                System.err.println("Could not record monitoring event: "
                        + loggingException.getMessage());
            }
        }
    }

    private static BigDecimal callFunction(Connection connection,
                                           int productId,
                                           BigDecimal taxRate)
            throws SQLException {
        String sql = "SELECT jdbc_demo_monitored_total_price(?, ?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, productId);
            statement.setBigDecimal(2, taxRate);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    return resultSet.getBigDecimal(1);
                }
                throw new SQLException("Function returned no result.");
            }
        }
    }

    private static void recordEvent(Connection connection,
                                    String eventType,
                                    String functionName,
                                    String outcome,
                                    Long elapsedMillis,
                                    String sqlState,
                                    String details) throws SQLException {
        String sql = """
                INSERT INTO jdbc_demo_function_monitor_events
                    (event_type, function_name, outcome, elapsed_millis,
                     sql_state, details)
                VALUES (?, ?, ?, ?, ?, ?)
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, eventType);
            statement.setString(2, functionName);
            statement.setString(3, outcome);

            if (elapsedMillis == null) {
                statement.setNull(4, Types.BIGINT);
            } else {
                statement.setLong(4, elapsedMillis);
            }

            statement.setString(5, sqlState);
            statement.setString(6, details);
            statement.executeUpdate();
        }
    }

    private static void showDatabaseDiagnostics(Connection connection)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();

        System.out.println("Database: " + metadata.getDatabaseProductName());
        System.out.println("Version: " + metadata.getDatabaseProductVersion());
        System.out.println("Driver: " + metadata.getDriverName());
        System.out.println("Driver version: " + metadata.getDriverVersion());
        System.out.println("Auto-commit: " + connection.getAutoCommit());
        System.out.println("Read-only: " + connection.isReadOnly());
    }

    private static void showRecentEvents(Connection connection)
            throws SQLException {
        String sql = """
                SELECT event_id, event_type, function_name, outcome,
                       elapsed_millis, sql_state, details, recorded_at
                FROM jdbc_demo_function_monitor_events
                ORDER BY event_id DESC
                LIMIT 20
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {

            boolean found = false;
            while (resultSet.next()) {
                found = true;
                System.out.printf(
                        "#%d | %s | %s | %s | elapsed=%s ms | SQLState=%s | %s | %s%n",
                        resultSet.getLong("event_id"),
                        resultSet.getString("event_type"),
                        resultSet.getString("function_name"),
                        resultSet.getString("outcome"),
                        resultSet.getObject("elapsed_millis"),
                        resultSet.getString("sql_state"),
                        resultSet.getString("details"),
                        resultSet.getTimestamp("recorded_at"));
            }

            if (!found) {
                System.out.println("No monitoring events found.");
            }
        }
    }
}
