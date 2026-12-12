/*
 * Program 170: JDBCFunctionDeploymentDemo
 *
 * Demonstrates a repeatable PostgreSQL stored-function deployment workflow:
 *   1. Check the current deployment version.
 *   2. Create the demo table if needed.
 *   3. Install/update a versioned database function.
 *   4. Record the deployment version in a migration-history table.
 *   5. Verify the deployed function by calling it through JDBC.
 *
 * The deployment uses a transaction so the function change and migration
 * history entry succeed or fail together.
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - PostgreSQL JDBC driver: org.postgresql:postgresql
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Use a dedicated learning database. In production, migration ownership,
 * permissions, checksums, deployment locks, and rollback plans should be
 * handled by a migration platform such as Flyway or Liquibase.
 */

import java.math.BigDecimal;
import java.sql.*;

public class JDBCFunctionDeploymentDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final String MIGRATION_VERSION = "170";
    private static final String MIGRATION_DESCRIPTION =
            "Deploy product total price function";

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            deployFunction(connection);
            verifyDeployment(connection);
            runFunction(connection, 1, new BigDecimal("0.18"));

        } catch (SQLException exception) {
            System.err.println("Deployment failed: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void deployFunction(Connection connection)
            throws SQLException {
        boolean previousAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);

        try {
            createMigrationHistoryTable(connection);
            createProductsTable(connection);

            if (migrationAlreadyApplied(connection, MIGRATION_VERSION)) {
                System.out.println("Migration " + MIGRATION_VERSION
                        + " is already recorded.");
                connection.rollback();
                return;
            }

            installFunction(connection);
            recordMigration(connection);

            connection.commit();
            System.out.println("Migration " + MIGRATION_VERSION
                    + " deployed and recorded successfully.");

        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(previousAutoCommit);
        }
    }

    private static void createMigrationHistoryTable(Connection connection)
            throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_schema_history (
                    version VARCHAR(50) PRIMARY KEY,
                    description VARCHAR(200) NOT NULL,
                    installed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    installed_by TEXT NOT NULL
                )
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void createProductsTable(Connection connection)
            throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_deployment_products (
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

    private static boolean migrationAlreadyApplied(Connection connection,
                                                    String version)
            throws SQLException {
        String sql = """
                SELECT 1
                FROM jdbc_demo_schema_history
                WHERE version = ?
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, version);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static void installFunction(Connection connection)
            throws SQLException {
        String sql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_deployed_total_price(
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
                    FROM jdbc_demo_deployment_products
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
            statement.execute(sql);
        }
    }

    private static void recordMigration(Connection connection)
            throws SQLException {
        String sql = """
                INSERT INTO jdbc_demo_schema_history
                    (version, description, installed_by)
                VALUES (?, ?, CURRENT_USER)
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, MIGRATION_VERSION);
            statement.setString(2, MIGRATION_DESCRIPTION);
            statement.executeUpdate();
        }
    }

    private static void verifyDeployment(Connection connection)
            throws SQLException {
        String sql = """
                SELECT version, description, installed_at, installed_by
                FROM jdbc_demo_schema_history
                WHERE version = ?
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, MIGRATION_VERSION);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println("\nDeployment verification:");
                    System.out.println("Version: " + resultSet.getString("version"));
                    System.out.println("Description: "
                            + resultSet.getString("description"));
                    System.out.println("Installed at: "
                            + resultSet.getTimestamp("installed_at"));
                    System.out.println("Installed by: "
                            + resultSet.getString("installed_by"));
                } else {
                    throw new SQLException("Migration history record is missing.");
                }
            }
        }
    }

    private static void runFunction(Connection connection, int productId,
                                    BigDecimal taxRate) throws SQLException {
        seedProduct(connection, productId, "External SSD",
                new BigDecimal("4500.00"));

        String sql = "SELECT jdbc_demo_deployed_total_price(?, ?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, productId);
            statement.setBigDecimal(2, taxRate);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println("\nDeployed function result: "
                            + resultSet.getBigDecimal(1));
                }
            }
        }
    }

    private static void seedProduct(Connection connection, int productId,
                                    String name, BigDecimal price)
            throws SQLException {
        String sql = """
                INSERT INTO jdbc_demo_deployment_products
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
}
