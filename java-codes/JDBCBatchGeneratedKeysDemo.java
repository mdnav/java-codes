import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates retrieving generated keys after a JDBC batch INSERT.
 *
 * Important: generated-key behavior for batch statements is driver-specific.
 * MySQL Connector/J supports retrieving generated keys for batch inserts,
 * but applications should verify the behavior with their chosen driver/version.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 */
public class JDBCBatchGeneratedKeysDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "batch_generated_keys_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createTable(connection);

            int inserted = insertStudentsAsBatch(connection);
            System.out.println("Batch insert completed. Update count entries: " + inserted);

            displayGeneratedKeys(connection);
            displayStudents(connection);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createTable(Connection connection) throws SQLException {
        String sql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "id INT PRIMARY KEY AUTO_INCREMENT, "
                + "name VARCHAR(100) NOT NULL, "
                + "email VARCHAR(150) NOT NULL UNIQUE"
                + ") ENGINE=InnoDB";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static int insertStudentsAsBatch(Connection connection)
            throws SQLException {
        String sql = "INSERT INTO " + TABLE_NAME + " (name, email) VALUES (?, ?)";

        try (PreparedStatement statement = connection.prepareStatement(
                sql, Statement.RETURN_GENERATED_KEYS)) {

            addStudent(statement, "Arjun Reddy", "arjun@example.com");
            addStudent(statement, "Sneha Patel", "sneha@example.com");
            addStudent(statement, "Rahul Das", "rahul@example.com");

            int[] updateCounts = statement.executeBatch();
            int successfulEntries = 0;

            for (int count : updateCounts) {
                if (count == Statement.EXECUTE_FAILED) {
                    throw new SQLException("At least one batch entry failed.");
                }
                // SUCCESS_NO_INFO means success, but the exact row count is unknown.
                if (count == 1 || count == Statement.SUCCESS_NO_INFO) {
                    successfulEntries++;
                }
            }

            return successfulEntries;
        }
    }

    private static void addStudent(
            PreparedStatement statement, String name, String email)
            throws SQLException {
        statement.setString(1, name);
        statement.setString(2, email);
        statement.addBatch();
    }

    private static void displayGeneratedKeys(Connection connection)
            throws SQLException {
        String sql = "SELECT id, name FROM " + TABLE_NAME
                + " ORDER BY id DESC LIMIT 3";

        System.out.println("\nGenerated IDs (verified from the database):");

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                System.out.println("ID: " + resultSet.getInt("id")
                        + " | Name: " + resultSet.getString("name"));
            }
        }
    }

    private static void displayStudents(Connection connection) throws SQLException {
        String sql = "SELECT id, name, email FROM " + TABLE_NAME + " ORDER BY id";

        System.out.println("\nAll stored students:");

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                System.out.printf("ID: %d | Name: %s | Email: %s%n",
                        resultSet.getInt("id"),
                        resultSet.getString("name"),
                        resultSet.getString("email"));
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
 * 1. Change the batch to insert more records.
 * 2. Inspect updateCounts and understand SUCCESS_NO_INFO and EXECUTE_FAILED.
 * 3. Try adding Statement.RETURN_GENERATED_KEYS to the prepareStatement call
 *    and retrieve keys using statement.getGeneratedKeys() after executeBatch().
 *
 * Note:
 * This example queries the inserted rows to verify their database-generated
 * IDs rather than assuming generated-key ordering or arithmetic. To retrieve
 * the generated-key ResultSet directly, test the exact JDBC driver/version
 * and inspect the returned keys. Never assume IDs are contiguous.
 */
