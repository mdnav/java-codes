/*
 * Program 169: JDBCFunctionRollbackDemo
 *
 * Demonstrates a PostgreSQL stored-function migration and rollback strategy.
 * The migration installs V2 and switches an application-facing wrapper to
 * V2. The rollback restores the wrapper to V1 while retaining both versioned
 * functions, allowing a controlled recovery without deleting dependencies.
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - PostgreSQL JDBC driver: org.postgresql:postgresql
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * This demo uses transactional DDL supported by PostgreSQL. In production,
 * use reviewed, version-controlled migrations and test rollback scripts
 * against a staging database before deployment.
 */

import java.math.BigDecimal;
import java.sql.*;

public class JDBCFunctionRollbackDemo {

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
                installV1(connection);
                installV2(connection);
                pointWrapperToV1(connection);
                connection.commit();

                System.out.println("Before migration (wrapper -> V1):");
                callApplicationFunction(connection, 1, new BigDecimal("0.18"));

                System.out.println("\nApplying migration (wrapper -> V2)...");
                pointWrapperToV2(connection);
                connection.commit();
                callApplicationFunction(connection, 1, new BigDecimal("0.18"));

                System.out.println("\nRolling back application routing (wrapper -> V1)...");
                pointWrapperToV1(connection);
                connection.commit();
                callApplicationFunction(connection, 1, new BigDecimal("0.18"));

                System.out.println("\nCurrent function routing:");
                showWrapperDefinition(connection);

            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(true);
            }

        } catch (SQLException exception) {
            System.err.println("Database/migration error: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void createDemoTable(Connection connection)
            throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_rollback_products (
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
                INSERT INTO jdbc_demo_rollback_products
                    (product_id, product_name, base_price)
                VALUES (1, 'Laptop', 60000.00)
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
                CREATE OR REPLACE FUNCTION jdbc_demo_rollback_price_v1(
                    p_product_id INTEGER
                )
                RETURNS NUMERIC(12, 2)
                LANGUAGE SQL
                STABLE
                AS $$
                    SELECT base_price
                    FROM jdbc_demo_rollback_products
                    WHERE product_id = p_product_id
                $$
                """;
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void installV2(Connection connection) throws SQLException {
        String sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_rollback_price_v2(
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
                    FROM jdbc_demo_rollback_products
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

    private static void pointWrapperToV1(Connection connection)
            throws SQLException {
        String sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_rollback_application_price(
                    p_product_id INTEGER,
                    p_tax_rate NUMERIC
                )
                RETURNS NUMERIC(12, 2)
                LANGUAGE SQL
                STABLE
                AS $$
                    SELECT jdbc_demo_rollback_price_v1(p_product_id)
                $$
                """;
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void pointWrapperToV2(Connection connection)
            throws SQLException {
        String sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_rollback_application_price(
                    p_product_id INTEGER,
                    p_tax_rate NUMERIC
                )
                RETURNS NUMERIC(12, 2)
                LANGUAGE SQL
                STABLE
                AS $$
                    SELECT jdbc_demo_rollback_price_v2(p_product_id, p_tax_rate)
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
        String sql = "SELECT jdbc_demo_rollback_application_price(?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, productId);
            statement.setBigDecimal(2, taxRate);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println("Application price: "
                            + resultSet.getBigDecimal(1));
                }
            }
        }
    }

    private static void showWrapperDefinition(Connection connection)
            throws SQLException {
        String sql = """
                SELECT pg_get_functiondef(p.oid)
                FROM pg_proc p
                JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = current_schema()
                  AND p.proname = 'jdbc_demo_rollback_application_price'
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            if (resultSet.next()) {
                System.out.println(resultSet.getString(1));
            } else {
                System.out.println("Wrapper function not found.");
            }
        }
    }
}
