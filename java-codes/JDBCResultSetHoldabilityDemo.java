import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates JDBC ResultSet holdability and cursor behavior at commit.
 *
 * CLOSE_CURSORS_AT_COMMIT:
 *   Open ResultSets are closed when the current transaction is committed.
 *
 * HOLD_CURSORS_OVER_COMMIT:
 *   Open ResultSets remain open across a commit, if supported by the driver.
 *
 * Holdability support is database/driver-specific. This demo asks the driver
 * for each mode, checks the actual holdability, and reports unsupported modes.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 */
public class JDBCResultSetHoldabilityDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "resultset_holdability_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedTable(connection);
            showDriverSupport(connection);

            demonstrateHoldability(connection, ResultSet.CLOSE_CURSORS_AT_COMMIT);
            demonstrateHoldability(connection, ResultSet.HOLD_CURSORS_OVER_COMMIT);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createAndSeedTable(Connection connection) throws SQLException {
        String createSql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "id INT PRIMARY KEY, "
                + "name VARCHAR(100) NOT NULL"
                + ") ENGINE=InnoDB";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(createSql);
            statement.executeUpdate("DELETE FROM " + TABLE_NAME);
            statement.executeUpdate("INSERT INTO " + TABLE_NAME
                    + " (id, name) VALUES "
                    + "(1, 'Aarav'), (2, 'Diya'), (3, 'Kabir')");
        }
    }

    private static void showDriverSupport(Connection connection) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();

        System.out.println("Database: " + metadata.getDatabaseProductName());
        System.out.println("Driver: " + metadata.getDriverName());
        System.out.println("Default ResultSet holdability: "
                + holdabilityName(connection.getHoldability()));
        System.out.println("Supports HOLD_CURSORS_OVER_COMMIT: "
                + metadata.supportsResultSetHoldability(ResultSet.HOLD_CURSORS_OVER_COMMIT));
        System.out.println("Supports CLOSE_CURSORS_AT_COMMIT: "
                + metadata.supportsResultSetHoldability(ResultSet.CLOSE_CURSORS_AT_COMMIT));
    }

    private static void demonstrateHoldability(Connection connection, int holdability) {
        System.out.println("\n=== " + holdabilityName(holdability) + " ===");

        boolean originalAutoCommit;
        try {
            originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);

            try (Statement statement = connection.createStatement(
                    ResultSet.TYPE_SCROLL_INSENSITIVE,
                    ResultSet.CONCUR_READ_ONLY,
                    holdability);
                 ResultSet resultSet = statement.executeQuery(
                         "SELECT id, name FROM " + TABLE_NAME + " ORDER BY id")) {

                System.out.println("Actual holdability: "
                        + holdabilityName(resultSet.getHoldability()));

                if (resultSet.next()) {
                    System.out.println("Before commit: " + resultSet.getInt("id")
                            + " - " + resultSet.getString("name"));
                }

                connection.commit();
                System.out.println("Transaction committed.");

                try {
                    if (resultSet.isClosed()) {
                        System.out.println("ResultSet is closed after commit.");
                    } else if (resultSet.next()) {
                        System.out.println("ResultSet remains open; next row: "
                                + resultSet.getInt("id") + " - "
                                + resultSet.getString("name"));
                    } else {
                        System.out.println("ResultSet remains open, but no more rows.");
                    }
                } catch (SQLException e) {
                    System.out.println("Could not continue using ResultSet after commit: "
                            + e.getMessage());
                }
            }

        } catch (SQLException e) {
            System.out.println("This holdability mode could not be demonstrated: "
                    + e.getMessage());
            try {
                connection.rollback();
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
                System.err.println("Rollback also failed: " + rollbackError.getMessage());
            }
        } finally {
            try {
                connection.setAutoCommit(true);
            } catch (SQLException e) {
                System.err.println("Could not restore auto-commit: " + e.getMessage());
            }
        }
    }

    private static String holdabilityName(int holdability) {
        if (holdability == ResultSet.HOLD_CURSORS_OVER_COMMIT) {
            return "HOLD_CURSORS_OVER_COMMIT";
        }
        if (holdability == ResultSet.CLOSE_CURSORS_AT_COMMIT) {
            return "CLOSE_CURSORS_AT_COMMIT";
        }
        return "UNKNOWN (" + holdability + ")";
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Compare the two holdability modes on your JDBC driver.
 * 2. Inspect DatabaseMetaData.supportsResultSetHoldability().
 * 3. Check ResultSet.isClosed() after commit.
 *
 * Important:
 * - A driver may reject a requested holdability mode.
 * - Check getHoldability() to see the actual mode of a ResultSet.
 * - Holdability controls cursor lifetime across commit; it does not control
 *   transaction isolation or whether other transactions can see changes.
 * - Always close ResultSets and Statements when finished.
 */
