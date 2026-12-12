/*
 * Program 168: JDBCFunctionMigrationDemo
 *
 * Demonstrates a controlled PostgreSQL stored-function migration:
 *   1. Install the original V1 function.
 *   2. Install V2 alongside V1 (expand phase).
 *   3. Switch the application-facing wrapper to V2 (migration phase).
 *   4. Verify the wrapper result and inspect installed function versions.
 *
 * The old V1 function remains available during the migration, allowing
 * older application code to continue working until it is retired.
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - PostgreSQL JDBC driver: org.postgresql:postgresql
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Run this example against a dedicated learning database. The migration
 * statements are idempotent for this demo schema; production migrations
 * should be managed, reviewed, and versioned with a migration tool.
 */

import java.math.BigDecimal;
import java.sql.*;

public class JDBCFunctionMigrationDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            connection.setAutoCommit(false);
            try {
                createDemoTable(connection);
                seedProduct(connection);

                System.out.println("Phase 1: install V1");
                installV1(connection);
                connection.commit();
                callApplicationFunction(connection, 1, new BigDecimal("0.18"));

                System.out.println("\nPhase 2: expand - install V2 without removing V1");
                installV2(connection);
                connection.commit();
                callApplicationFunction(connection, 1, new BigDecimal("0.18"));

                System.out.println("\nPhase 3: migrate - switch application wrapper to V2");
                switchApplicationWrapperToV2(connection);
                connection.commit();
                callApplicationFunction(connection, 1, new BigDecimal("0.18"));

                System.out.println("\nMigration verification:");
                showFunctionDefinitions(connection);

            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(true);
            }

        } catch (SQLException exception) {
            System.err.println("Migration/database error: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void createDemoTable(Connection connection)
            throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_migration_products (
                    product_id INTEGER PRIMARY KEY,
                    product_name VARCHAR(100) NOT NULL,
                    base_price NUMERIC(12, 2) NOT NULL
                        CHECK (base_price >= 0)
                )
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void seedProduct(Connection connection) throws SQLException {
        String sql = """
                INSERT INTO jdbc_demo_migration_products
                    (product_id, product_name, base_price)
                VALUES (1, 'Monitor', 5000.00)
                ON CONFLICT (product_id) DO UPDATE
                SET product_name = EXCLUDED.product_name,
                    base_price = EXCLUDED.base_price
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void installV1(Connection connection) throws SQLException {
        String sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_migration_price_v1(
                    p_product_id INTEGER
                )
                RETURNS NUMERIC(12, 2)
                LANGUAGE SQL
                STABLE
                AS $$
                    SELECT base_price
                    FROM jdbc_demo_migration_products
                    WHERE product_id = p_product_id
                $$
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void installV2(Connection connection) throws SQLException {
        String sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_migration_price_v2(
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
                    FROM jdbc_demo_migration_products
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
    }

    private static void switchApplicationWrapperToV2(Connection connection)
            throws SQLException {
        String sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_application_price(
                    p_product_id INTEGER,
                    p_tax_rate NUMERIC
                )
                RETURNS NUMERIC(12, 2)
                LANGUAGE SQL
                STABLE
                AS $$
                    SELECT jdbc_demo_migration_price_v2(
                        p_product_id, p_tax_rate
                    )
                $$
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void callApplicationFunction(Connection connection,
                                                int productId,
                                                BigDecimal taxRate)
            throws SQLException {
        String sql = "SELECT jdbc_demo_application_price(?, ?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, productId);
            statement.setBigDecimal(2, taxRate);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println("Application function result: "
                            + resultSet.getBigDecimal(1));
                }
            }
        }
    }

    private static void showFunctionDefinitions(Connection connection)
            throws SQLException {
        String sql = """
                SELECT p.proname AS function_name,
                       pg_get_function_identity_arguments(p.oid) AS arguments,
                       pg_get_function_result(p.oid) AS return_type
                FROM pg_proc p
                JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = current_schema()
                  AND p.proname IN (
                      'jdbc_demo_migration_price_v1',
                      'jdbc_demo_migration_price_v2',
                      'jdbc_demo_application_price'
                  )
                ORDER BY p.proname
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                System.out.printf("%s(%s) RETURNS %s%n",
                        resultSet.getString("function_name"),
                        resultSet.getString("arguments"),
                        resultSet.getString("return_type"));
            }
        }
    }
}
