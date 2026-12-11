import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates JDBC ResultSet concurrency modes.
 *
 * CONCUR_READ_ONLY:
 *   The ResultSet is intended for reading; update methods are not allowed.
 *
 * CONCUR_UPDATABLE:
 *   The ResultSet may support row updates, insertions, and deletions.
 *   Actual support depends on the query, database, and JDBC driver.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * The demo creates and resets its own table.
 */
public class JDBCResultSetConcurrencyDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "resultset_concurrency_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedTable(connection);

            demonstrateReadOnly(connection);
            demonstrateUpdatable(connection);
            displayStudents(connection);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createAndSeedTable(Connection connection) throws SQLException {
        String createSql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "id INT PRIMARY KEY, "
                + "name VARCHAR(100) NOT NULL, "
                + "department VARCHAR(100) NOT NULL"
                + ") ENGINE=InnoDB";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(createSql);
            statement.executeUpdate("DELETE FROM " + TABLE_NAME);
            statement.executeUpdate("INSERT INTO " + TABLE_NAME
                    + " (id, name, department) VALUES "
                    + "(1, 'Aarav', 'Computer Science'), "
                    + "(2, 'Diya', 'Electronics'), "
                    + "(3, 'Kabir', 'Mechanical')");
        }
    }

    private static void demonstrateReadOnly(Connection connection)
            throws SQLException {
        System.out.println("\n=== CONCUR_READ_ONLY ===");

        String sql = "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id";

        try (Statement statement = connection.createStatement(
                ResultSet.TYPE_FORWARD_ONLY,
                ResultSet.CONCUR_READ_ONLY);
             ResultSet resultSet = statement.executeQuery(sql)) {

            printCapabilities(resultSet);

            while (resultSet.next()) {
                System.out.printf("ID: %d | Name: %s%n",
                        resultSet.getInt("id"), resultSet.getString("name"));
            }

            System.out.println("Rows can be read, but updateRow() is not permitted.");
        }
    }

    private static void demonstrateUpdatable(Connection connection)
            throws SQLException {
        System.out.println("\n=== CONCUR_UPDATABLE ===");

        String sql = "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id";

        try (Statement statement = connection.createStatement(
                ResultSet.TYPE_SCROLL_INSENSITIVE,
                ResultSet.CONCUR_UPDATABLE);
             ResultSet resultSet = statement.executeQuery(sql)) {

            printCapabilities(resultSet);

            if (resultSet.next()) {
                int id = resultSet.getInt("id");
                resultSet.updateString("department", "Computer Engineering");
                resultSet.updateRow();

                System.out.println("Updated department for student ID " + id
                        + " using updateRow().");
            }
        } catch (SQLException e) {
            System.err.println("Driver/database did not allow an updatable ResultSet: "
                    + e.getMessage());
            throw e;
        }
    }

    private static void printCapabilities(ResultSet resultSet) throws SQLException {
        int concurrency = resultSet.getConcurrency();
        int type = resultSet.getType();

        System.out.println("Requested/actual cursor type: " + cursorTypeName(type));
        System.out.println("Actual concurrency: "
                + (concurrency == ResultSet.CONCUR_READ_ONLY
                ? "CONCUR_READ_ONLY" : "CONCUR_UPDATABLE"));
    }

    private static String cursorTypeName(int type) {
        switch (type) {
            case ResultSet.TYPE_FORWARD_ONLY:
                return "TYPE_FORWARD_ONLY";
            case ResultSet.TYPE_SCROLL_INSENSITIVE:
                return "TYPE_SCROLL_INSENSITIVE";
            case ResultSet.TYPE_SCROLL_SENSITIVE:
                return "TYPE_SCROLL_SENSITIVE";
            default:
                return "UNKNOWN";
        }
    }

    private static void displayStudents(Connection connection) throws SQLException {
        String sql = "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id";

        System.out.println("\nFinal database records:");

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                System.out.printf("ID: %d | Name: %s | Department: %s%n",
                        resultSet.getInt("id"),
                        resultSet.getString("name"),
                        resultSet.getString("department"));
            }
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Change CONCUR_UPDATABLE to CONCUR_READ_ONLY and observe the result.
 * 2. Check getConcurrency() instead of assuming the requested mode was granted.
 * 3. Try an updatable query containing a JOIN or aggregate and observe whether
 *    your JDBC driver supports it.
 *
 * Notes:
 * - A driver may reject an unsupported concurrency mode or downgrade it.
 * - Updatable ResultSets generally work best with simple single-table queries.
 * - CONCUR_UPDATABLE does not by itself guarantee conflict-free concurrent
 *   application updates; transaction isolation and database locking still matter.
 */
