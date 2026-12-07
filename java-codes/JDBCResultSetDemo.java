import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;

public class JDBCResultSetDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC ResultSet Demo ===");

        String createTableSQL = """
                CREATE TABLE IF NOT EXISTS resultset_students (
                    id INT PRIMARY KEY,
                    name VARCHAR(100) NOT NULL,
                    age INT NOT NULL,
                    marks DOUBLE NOT NULL
                )
                """;

        String insertSQL = """
                INSERT INTO resultset_students (id, name, age, marks)
                VALUES (?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    name = VALUES(name),
                    age = VALUES(age),
                    marks = VALUES(marks)
                """;

        String selectSQL =
                "SELECT id, name, age, marks FROM resultset_students ORDER BY id";

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            // Create a dedicated table and insert repeatable sample data.
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate(createTableSQL);
            }

            try (PreparedStatement insert =
                         connection.prepareStatement(insertSQL)) {
                addStudent(insert, 301, "Naveed", 21, 92.5);
                addStudent(insert, 302, "Aisha", 20, 88.0);
                addStudent(insert, 303, "Rahul", 22, 79.5);
                insert.executeBatch();
            }

            // 1. Basic forward-only ResultSet navigation.
            System.out.println("\n--- Basic ResultSet Navigation ---");
            try (PreparedStatement statement =
                         connection.prepareStatement(selectSQL);
                 ResultSet resultSet = statement.executeQuery()) {

                while (resultSet.next()) {
                    int id = resultSet.getInt("id");
                    String name = resultSet.getString("name");
                    int age = resultSet.getInt("age");
                    double marks = resultSet.getDouble("marks");

                    System.out.println("ID: " + id
                            + ", Name: " + name
                            + ", Age: " + age
                            + ", Marks: " + marks);
                }
            }

            // 2. Read column information through ResultSetMetaData.
            System.out.println("\n--- ResultSetMetaData ---");
            try (PreparedStatement statement =
                         connection.prepareStatement(selectSQL);
                 ResultSet resultSet = statement.executeQuery()) {

                ResultSetMetaData metadata = resultSet.getMetaData();
                int columnCount = metadata.getColumnCount();

                System.out.println("Number of columns: " + columnCount);
                for (int column = 1; column <= columnCount; column++) {
                    System.out.println(
                            "Column " + column
                                    + ": " + metadata.getColumnName(column)
                                    + " (" + metadata.getColumnTypeName(column) + ")"
                    );
                }
            }

            // 3. Scrollable ResultSet supports movement in both directions.
            System.out.println("\n--- Scrollable ResultSet Navigation ---");
            try (PreparedStatement statement = connection.prepareStatement(
                    selectSQL,
                    ResultSet.TYPE_SCROLL_INSENSITIVE,
                    ResultSet.CONCUR_READ_ONLY);
                 ResultSet resultSet = statement.executeQuery()) {

                if (resultSet.first()) {
                    System.out.println("First student: "
                            + resultSet.getString("name"));
                }

                if (resultSet.last()) {
                    System.out.println("Last student: "
                            + resultSet.getString("name"));
                }

                if (resultSet.absolute(2)) {
                    System.out.println("Student at row 2: "
                            + resultSet.getString("name"));
                }

                if (resultSet.previous()) {
                    System.out.println("Previous student: "
                            + resultSet.getString("name"));
                }

                resultSet.beforeFirst();
                System.out.println("All rows in reverse order:");
                while (resultSet.next()) {
                    // Move to the final row, then navigate backwards below.
                }

                while (resultSet.previous()) {
                    System.out.println(resultSet.getInt("id")
                            + " - " + resultSet.getString("name"));
                }
            }

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nResultSet demonstration completed.");
    }

    private static void addStudent(
            PreparedStatement statement,
            int id,
            String name,
            int age,
            double marks) throws SQLException {

        statement.setInt(1, id);
        statement.setString(2, name);
        statement.setInt(3, age);
        statement.setDouble(4, marks);
        statement.addBatch();
    }
}
