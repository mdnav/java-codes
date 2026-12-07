import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public class JDBCPreparedStatementDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC PreparedStatement Demo ===");

        String createTableSQL = """
                CREATE TABLE IF NOT EXISTS students (
                    id INT PRIMARY KEY AUTO_INCREMENT,
                    name VARCHAR(100) NOT NULL,
                    age INT NOT NULL
                )
                """;

        String insertSQL =
                "INSERT INTO students (name, age) VALUES (?, ?)";

        String selectSQL =
                "SELECT id, name, age FROM students ORDER BY id";

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            // Create the table if it does not already exist.
            try (PreparedStatement createStatement =
                         connection.prepareStatement(createTableSQL)) {
                createStatement.executeUpdate();
                System.out.println("Students table is ready.");
            }

            // Insert data safely using parameter placeholders.
            try (PreparedStatement insertStatement =
                         connection.prepareStatement(insertSQL)) {

                insertStatement.setString(1, "Naveed");
                insertStatement.setInt(2, 21);
                int firstRows = insertStatement.executeUpdate();

                insertStatement.setString(1, "Aisha");
                insertStatement.setInt(2, 20);
                int secondRows = insertStatement.executeUpdate();

                System.out.println("\n--- Insert Records ---");
                System.out.println("First insert affected rows: " + firstRows);
                System.out.println("Second insert affected rows: " + secondRows);
            }

            // Retrieve records using ResultSet.
            try (PreparedStatement selectStatement =
                         connection.prepareStatement(selectSQL);
                 ResultSet resultSet = selectStatement.executeQuery()) {

                System.out.println("\n--- Student Records ---");
                while (resultSet.next()) {
                    int id = resultSet.getInt("id");
                    String name = resultSet.getString("name");
                    int age = resultSet.getInt("age");

                    System.out.println(
                            "ID: " + id + ", Name: " + name + ", Age: " + age
                    );
                }
            }

            // A parameterized search example.
            String searchSQL =
                    "SELECT id, name, age FROM students WHERE age >= ?";

            try (PreparedStatement searchStatement =
                         connection.prepareStatement(searchSQL)) {
                searchStatement.setInt(1, 21);

                try (ResultSet resultSet = searchStatement.executeQuery()) {
                    System.out.println("\n--- Students Aged 21 or Older ---");
                    while (resultSet.next()) {
                        System.out.println(
                                resultSet.getString("name")
                                        + " - Age " + resultSet.getInt("age")
                        );
                    }
                }
            }

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nPreparedStatement demonstration completed.");
    }
}
