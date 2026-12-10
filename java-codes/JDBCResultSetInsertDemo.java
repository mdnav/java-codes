import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates inserting a database row through an updatable JDBC ResultSet.
 *
 * Key methods:
 * - moveToInsertRow(): moves the cursor to the special insert row.
 * - updateXXX(): supplies values for the new row's columns.
 * - insertRow(): inserts the row into the database.
 * - moveToCurrentRow(): returns the cursor to its previous position.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * The example creates and resets its own table.
 */
public class JDBCResultSetInsertDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "resultset_insert_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedTable(connection);

            insertStudent(connection, 3, "Kabir", "Mechanical");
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
                    + "(2, 'Diya', 'Electronics')");
        }
    }

    private static void insertStudent(
            Connection connection, int id, String name, String department)
            throws SQLException {

        String sql = "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id";

        try (Statement statement = connection.createStatement(
                ResultSet.TYPE_SCROLL_INSENSITIVE,
                ResultSet.CONCUR_UPDATABLE);
             ResultSet resultSet = statement.executeQuery(sql)) {

            resultSet.moveToInsertRow();

            try {
                resultSet.updateInt("id", id);
                resultSet.updateString("name", name);
                resultSet.updateString("department", department);

                resultSet.insertRow();
                System.out.println("Inserted student through ResultSet: " + name);
            } finally {
                // Return the cursor to its position before the insert row.
                resultSet.moveToCurrentRow();
            }
        }
    }

    private static void displayStudents(Connection connection) throws SQLException {
        String sql = "SELECT id, name, department FROM " + TABLE_NAME + " ORDER BY id";

        System.out.println("\nStudents in the database:");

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
 * 1. Change the inserted student's values and run the program.
 * 2. Try inserting an ID that already exists and observe the constraint error.
 * 3. Experiment with generated identity columns and driver support.
 *
 * Notes:
 * - The query must produce an updatable ResultSet.
 * - A simple query against one table is generally the safest choice.
 * - The insert-row cursor is a special row used only to supply insert values.
 * - Not all JDBC drivers support updatable ResultSets in the same way.
 * - In production code, a PreparedStatement INSERT is usually clearer.
 */
