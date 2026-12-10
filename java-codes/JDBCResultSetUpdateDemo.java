import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates an updatable JDBC ResultSet.
 *
 * The example uses ResultSet.updateString(), updateRow(), and deleteRow()
 * to modify database records through the ResultSet cursor.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * The demo creates and seeds its own table. It resets the sample data
 * each time it runs.
 */
public class JDBCResultSetUpdateDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "resultset_update_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedTable(connection);

            updateStudentThroughResultSet(connection, 2, "Diya Sharma");
            deleteStudentThroughResultSet(connection, 3);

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
                    + "(3, 'Kabir', 'Mechanical'), "
                    + "(4, 'Meera', 'Civil')");
        }
    }

    private static void updateStudentThroughResultSet(
            Connection connection, int studentId, String newName) throws SQLException {

        String sql = "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id";

        try (Statement statement = connection.createStatement(
                ResultSet.TYPE_SCROLL_INSENSITIVE,
                ResultSet.CONCUR_UPDATABLE);
             ResultSet resultSet = statement.executeQuery(sql)) {

            while (resultSet.next()) {
                if (resultSet.getInt("id") == studentId) {
                    resultSet.updateString("name", newName);
                    resultSet.updateRow();

                    System.out.println("Updated student ID " + studentId
                            + " to name: " + newName);
                    return;
                }
            }

            System.out.println("Student ID " + studentId + " was not found.");
        }
    }

    private static void deleteStudentThroughResultSet(
            Connection connection, int studentId) throws SQLException {

        String sql = "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id";

        try (Statement statement = connection.createStatement(
                ResultSet.TYPE_SCROLL_INSENSITIVE,
                ResultSet.CONCUR_UPDATABLE);
             ResultSet resultSet = statement.executeQuery(sql)) {

            while (resultSet.next()) {
                if (resultSet.getInt("id") == studentId) {
                    resultSet.deleteRow();
                    System.out.println("Deleted student ID " + studentId);
                    return;
                }
            }

            System.out.println("Student ID " + studentId + " was not found.");
        }
    }

    private static void displayStudents(Connection connection) throws SQLException {
        String sql = "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id";

        System.out.println("\nStudents after ResultSet changes:");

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
 * 1. Try updateInt() or updateString() on another column.
 * 2. Try inserting a row using moveToInsertRow(), updateXXX(), and insertRow().
 * 3. Check whether your JDBC driver supports CONCUR_UPDATABLE.
 *
 * Notes:
 * - Not every query can produce an updatable ResultSet.
 * - Simple queries against a single table are more likely to be updatable.
 * - Joins, aggregates, DISTINCT, and some computed columns can prevent updates.
 * - JDBC driver and database support varies; check ResultSet.getConcurrency().
 * - For production applications, explicit UPDATE and DELETE statements are
 *   often clearer and easier to control than updatable ResultSets.
 */
