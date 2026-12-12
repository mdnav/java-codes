/*
 * Program 167: JDBCFunctionVersioningDemo
 *
 * PostgreSQL-specific demonstration of versioning stored functions.
 * Version 1 returns a product's base price. Version 2 accepts a tax rate
 * and returns the price including tax. Keeping both function names allows
 * existing callers to migrate deliberately.
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - PostgreSQL JDBC driver: org.postgresql:postgresql
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * This is an educational migration example. In production, use a migration
 * tool, schema-qualified objects, controlled permissions, and compatibility
 * tests before changing application callers.
 */

import java.math.BigDecimal;
import java.sql.*;

public class JDBCFunctionVersioningDemo {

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

            installObjects(connection);
            seedProduct(connection, 1, "Keyboard", new BigDecimal("1000.00"));

            System.out.println("Version 1: base price");
            callVersionOne(connection, 1);

            System.out.println("\nVersion 2: price including 18% tax");
            callVersionTwo(connection, 1, new BigDecimal("0.18"));

            System.out.println("\nInstalled versions:");
            listInstalledVersions(connection);

        } catch (SQLException exception) {
            System.err.println("Database error: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void installObjects(Connection connection) throws SQLException {
        String tableSql = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_versioned_products (
                    product_id INTEGER PRIMARY KEY,
                    product_name VARCHAR(100) NOT NULL,
                    base_price NUMERIC(12, 2) NOT NULL
                        CHECK (base_price >= 0)
                )
                """;

        String v1Sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_product_price_v1(
                    p_product_id INTEGER
                )
                RETURNS NUMERIC(12, 2)
                LANGUAGE SQL
                STABLE
                AS $$
                    SELECT base_price
                    FROM jdbc_demo_versioned_products
                    WHERE product_id = p_product_id
                $$
                """;

        String v2Sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_product_price_v2(
                    p_product_id INTEGER,
                    p_tax_rate NUMERIC
                )
                RETURNS NUMERIC(12, 2)
                LANGUAGE plpgsql
                STABLE
                AS $$
                DECLARE
                    v_base_price NUMERIC(12, 2);
                BEGIN
                    IF p_tax_rate IS NULL OR p_tax_rate < 0 OR p_tax_rate > 1 THEN
                        RAISE EXCEPTION 'Tax rate must be between 0 and 1'
                            USING ERRCODE = '22023';
                    END IF;

                    SELECT base_price
                    INTO v_base_price
                    FROM jdbc_demo_versioned_products
                    WHERE product_id = p_product_id;

                    IF NOT FOUND THEN
                        RAISE EXCEPTION 'Product % not found', p_product_id
                            USING ERRCODE = 'P0002';
                    END IF;

                    RETURN ROUND(v_base_price * (1 + p_tax_rate), 2);
                END;
                $$
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(tableSql);
            statement.execute(v1Sql);
            statement.execute(v2Sql);
        }
    }

    private static void seedProduct(Connection connection, int productId,
                                    String name, BigDecimal price)
            throws SQLException {
        String sql = """
                INSERT INTO jdbc_demo_versioned_products
                    (product_id, product_name, base_price)
                VALUES (?, ?, ?)
                ON CONFLICT (product_id) DO UPDATE
                SET product_name = EXCLUDED.product_name,
                    base_price = EXCLUDED.base_price
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, productId);
            statement.setString(2, name);
            statement.setBigDecimal(3, price);
            statement.executeUpdate();
        }
    }

    private static void callVersionOne(Connection connection, int productId)
            throws SQLException {
        String sql = "SELECT jdbc_demo_product_price_v1(?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, productId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    BigDecimal price = resultSet.getBigDecimal(1);
                    System.out.println(price == null
                            ? "Product not found."
                            : "Base price: " + price);
                }
            }
        }
    }

    private static void callVersionTwo(Connection connection, int productId,
                                       BigDecimal taxRate) throws SQLException {
        String sql = "SELECT jdbc_demo_product_price_v2(?, ?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, productId);
            statement.setBigDecimal(2, taxRate);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println("Price with tax: "
                            + resultSet.getBigDecimal(1));
                }
            }
        }
    }

    private static void listInstalledVersions(Connection connection)
            throws SQLException {
        String sql = """
                SELECT p.proname,
                       pg_get_function_identity_arguments(p.oid) AS arguments,
                       pg_get_function_result(p.oid) AS return_type
                FROM pg_proc p
                JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = current_schema()
                  AND p.proname IN (
                      'jdbc_demo_product_price_v1',
                      'jdbc_demo_product_price_v2'
                  )
                ORDER BY p.proname
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                System.out.printf("%s(%s) RETURNS %s%n",
                        resultSet.getString("proname"),
                        resultSet.getString("arguments"),
                        resultSet.getString("return_type"));
            }
        }
    }
}
