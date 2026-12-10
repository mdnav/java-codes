import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates JDBC ResultSet cursor navigation.
 *
 * Shows the difference between:
 * - TYPE_FORWARD_ONLY: cursor moves forward through rows.
 * - TYPE_SCROLL_INSENSITIVE: cursor can move forward, backward, and to
 *   an absolute or relative row position; it does not reflect later changes
 *   made by other transactions.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * The demo creates and populates its own table.
 */
public class JDBCResultSetNavigationDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "resultset_navigation_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedTable(connection);

            demonstrateForwardOnly(connection);
            demonstrateScrollable(connection);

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
                    + "(3, 'Kabir', 'Mechanical'), "
                    + "(4, 'Meera', 'Civil')");
        }
    }

    private static void demonstrateForwardOnly(Connection connection)
            throws SQLException {
        System.out.println("\n=== Forward-only ResultSet ===");

        try (Statement statement = connection.createStatement(
                ResultSet.TYPE_FORWARD_ONLY,
                ResultSet.CONCUR_READ_ONLY);
             ResultSet resultSet = statement.executeQuery(
                     "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id")) {

            printCursorType(resultSet);
            while (resultSet.next()) {
                printCurrentRow(resultSet);
            }

            // Calling previous() on a forward-only ResultSet is not supported.
        }
    }

    private static void demonstrateScrollable(Connection connection)
            throws SQLException {
        System.out.println("\n=== Scroll-insensitive ResultSet ===");

        try (Statement statement = connection.createStatement(
                ResultSet.TYPE_SCROLL_INSENSITIVE,
                ResultSet.CONCUR_READ_ONLY);
             ResultSet resultSet = statement.executeQuery(
                     "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id")) {

            printCursorType(resultSet);

            System.out.println("\nMove to the last row:");
            if (resultSet.last()) {
                printCurrentRow(resultSet);
            }

            System.out.println("\nMove to the first row:");
            if (resultSet.first()) {
                printCurrentRow(resultSet);
            }

            System.out.println("\nMove to absolute row 3:");
            if (resultSet.absolute(3)) {
                printCurrentRow(resultSet);
            }

            System.out.println("\nMove one row backward:");
            if (resultSet.previous()) {
                printCurrentRow(resultSet);
            }

            System.out.println("\nMove two rows forward from current position:");
            if (resultSet.relative(2)) {
                printCurrentRow(resultSet);
            }

            System.out.println("\nTotal rows: " + resultSet.last()
                    + " (cursor is now at last row)");
            System.out.println("Row count: " + resultSet.getRow());
        }
    }

    private static void printCursorType(ResultSet resultSet) throws SQLException {
        ResultSetMetaData metadata = resultSet.getMetaData();

        System.out.println("Cursor type: " + cursorTypeName(resultSet.getType()));
        System.out.println("Concurrency: "
                + (resultSet.getConcurrency() == ResultSet.CONCUR_READ_ONLY
                ? "READ_ONLY" : "UPDATABLE"));
        System.out.println("Column count: " + metadata.getColumnCount());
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

    private static void printCurrentRow(ResultSet resultSet) throws SQLException {
        System.out.printf("Row %d | ID: %d | Name: %s | Department: %s%n",
                resultSet.getRow(),
                resultSet.getInt("id"),
                resultSet.getString("name"),
                resultSet.getString("department"));
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Try calling previous() on the forward-only ResultSet and observe the
 *    SQLException or driver-specific unsupported-operation behavior.
 * 2. Replace TYPE_SCROLL_INSENSITIVE with TYPE_SCROLL_SENSITIVE and check
 *    whether your database driver supports it.
 * 3. Explore beforeFirst(), afterLast(), first(), last(), absolute(), and
 *    relative().
 *
 * Notes:
 * - Scrollable ResultSets may require additional driver/database resources.
 * - Always check the boolean return value of cursor movement methods.
 * - TYPE_SCROLL_INSENSITIVE does not reflect changes made after the query.
 * - JDBC drivers are not required to support every ResultSet type.
 */
