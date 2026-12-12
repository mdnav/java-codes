/*
 * Program 171: JDBCFunctionDeploymentValidationDemo
 *
 * Demonstrates pre-deployment validation for a PostgreSQL stored function:
 *   - Verify required database objects exist.
 *   - Verify the database is reachable and identify the server version.
 *   - Check whether a migration version has already been recorded.
 *   - Validate the target table's expected columns and data types.
 *   - Install the function only after validation succeeds.
 *   - Record the migration and function deployment in one transaction.
 *
 * Prerequisites:
 *   - PostgreSQL database (for example, college_db)
 *   - PostgreSQL JDBC driver: org.postgresql:postgresql
 *   - Environment variables: DB_URL, DB_USER, DB_PASSWORD
 *
 * Run against a dedicated learning database. Production deployment systems
 * should also validate permissions, migration checksums, dependencies,
 * backups, and application compatibility.
 */

import java.sql.*;
import java.util.ArrayList;
import java.util.List;

public class JDBCFunctionDeploymentValidationDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    private static final String MIGRATION_VERSION = "171";
    private static final String MIGRATION_DESCRIPTION =
            "Validated deployment of customer status function";

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            System.out.println("Pre-deployment validation");
            validateDatabaseConnection(connection);
            createPrerequisiteObjects(connection);
            validateCustomerTable(connection);

            if (migrationAlreadyApplied(connection)) {
                System.out.println("Migration " + MIGRATION_VERSION
                        + " is already recorded. No deployment needed.");
                return;
            }

            deployFunction(connection);
            validateDeployedFunction(connection);

            System.out.println("\nDeployment validation completed successfully.");

        } catch (SQLException exception) {
            System.err.println("Validation/deployment failed: "
                    + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void validateDatabaseConnection(Connection connection)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();

        if (!connection.isValid(5)) {
            throw new SQLException("Database connection validation failed.");
        }

        System.out.println("Connected to: " + metadata.getDatabaseProductName());
        System.out.println("Database version: " + metadata.getDatabaseProductVersion());

        if (!"PostgreSQL".equalsIgnoreCase(metadata.getDatabaseProductName())) {
            throw new SQLException("This demonstration requires PostgreSQL.");
        }
    }

    private static void createPrerequisiteObjects(Connection connection)
            throws SQLException {
        String customerTable = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_validation_customers (
                    customer_id INTEGER PRIMARY KEY,
                    customer_name VARCHAR(100) NOT NULL,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE
                )
                """;

        String historyTable = """
                CREATE TABLE IF NOT EXISTS jdbc_demo_validation_history (
                    version VARCHAR(50) PRIMARY KEY,
                    description VARCHAR(200) NOT NULL,
                    installed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    installed_by TEXT NOT NULL
                )
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(customerTable);
            statement.execute(historyTable);
        }
    }

    private static void validateCustomerTable(Connection connection)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<String> problems = new ArrayList<>();

        try (ResultSet columns = metadata.getColumns(
                connection.getCatalog(),
                null,
                "jdbc_demo_validation_customers",
                null)) {

            boolean idFound = false;
            boolean nameFound = false;
            boolean activeFound = false;

            while (columns.next()) {
                String columnName = columns.getString("COLUMN_NAME");
                String typeName = columns.getString("TYPE_NAME");

                switch (columnName) {
                    case "customer_id" -> {
                        idFound = true;
                        if (!"int4".equalsIgnoreCase(typeName)
                                && !"integer".equalsIgnoreCase(typeName)) {
                            problems.add("customer_id must be INTEGER, found " + typeName);
                        }
                    }
                    case "customer_name" -> {
                        nameFound = true;
                        if (!"varchar".equalsIgnoreCase(typeName)
                                && !"character varying".equalsIgnoreCase(typeName)) {
                            problems.add("customer_name must be VARCHAR, found " + typeName);
                        }
                    }
                    case "is_active" -> {
                        activeFound = true;
                        if (!"bool".equalsIgnoreCase(typeName)
                                && !"boolean".equalsIgnoreCase(typeName)) {
                            problems.add("is_active must be BOOLEAN, found " + typeName);
                        }
                    }
                    default -> {
                        // Additional columns are allowed.
                    }
                }
            }

            if (!idFound) problems.add("Missing customer_id column.");
            if (!nameFound) problems.add("Missing customer_name column.");
            if (!activeFound) problems.add("Missing is_active column.");
        }

        if (!problems.isEmpty()) {
            throw new SQLException("Schema validation failed: "
                    + String.join(" ", problems));
        }

        System.out.println("Customer table schema: valid.");
    }

    private static boolean migrationAlreadyApplied(Connection connection)
            throws SQLException {
        String sql = """
                SELECT 1
                FROM jdbc_demo_validation_history
                WHERE version = ?
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, MIGRATION_VERSION);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static void deployFunction(Connection connection)
            throws SQLException {
        boolean previousAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);

        String functionSql = """
                CREATE OR REPLACE FUNCTION jdbc_demo_customer_is_active(
                    p_customer_id INTEGER
                )
                RETURNS BOOLEAN
                LANGUAGE plpgsql
                STABLE
                AS $$
                DECLARE
                    v_active BOOLEAN;
                BEGIN
                    SELECT is_active
                    INTO v_active
                    FROM jdbc_demo_validation_customers
                    WHERE customer_id = p_customer_id;

                    IF NOT FOUND THEN
                        RAISE EXCEPTION 'Customer % not found', p_customer_id
                            USING ERRCODE = 'P0002';
                    END IF;

                    RETURN v_active;
                END;
                $$
                """;

        String historySql = """
                INSERT INTO jdbc_demo_validation_history
                    (version, description, installed_by)
                VALUES (?, ?, CURRENT_USER)
                """;

        try {
            try (Statement statement = connection.createStatement()) {
                statement.execute(functionSql);
            }

            try (PreparedStatement statement =
                         connection.prepareStatement(historySql)) {
                statement.setString(1, MIGRATION_VERSION);
                statement.setString(2, MIGRATION_DESCRIPTION);
                statement.executeUpdate();
            }

            connection.commit();
            System.out.println("Function deployed and migration recorded.");

        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(previousAutoCommit);
        }
    }

    private static void validateDeployedFunction(Connection connection)
            throws SQLException {
        String sql = """
                SELECT p.proname,
                       pg_get_function_identity_arguments(p.oid) AS arguments,
                       pg_get_function_result(p.oid) AS return_type
                FROM pg_proc p
                JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = current_schema()
                  AND p.proname = 'jdbc_demo_customer_is_active'
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {

            if (!resultSet.next()) {
                throw new SQLException("Deployed function was not found.");
            }

            String arguments = resultSet.getString("arguments");
            String returnType = resultSet.getString("return_type");

            if (!"p_customer_id integer".equalsIgnoreCase(arguments)
                    || !"boolean".equalsIgnoreCase(returnType)) {
                throw new SQLException("Deployed function signature is unexpected: "
                        + arguments + " RETURNS " + returnType);
            }

            System.out.println("Function signature: "
                    + resultSet.getString("proname") + "(" + arguments
                    + ") RETURNS " + returnType);
        }
    }
}
