import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

public class JDBCBatchProcessingDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Batch Processing Demo ===");

        String createTableSQL = """
                CREATE TABLE IF NOT EXISTS batch_students (
                    id INT PRIMARY KEY,
                    name VARCHAR(100) NOT NULL,
                    age INT NOT NULL
                )
                """;

        String insertSQL =
                "INSERT INTO batch_students (id, name, age) VALUES (?, ?, ?)";

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            // Prepare a table for this demonstration.
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate(createTableSQL);
            }

            boolean originalAutoCommit = connection.getAutoCommit();

            try {
                // Group all inserts into one transaction.
                connection.setAutoCommit(false);

                try (PreparedStatement preparedStatement =
                             connection.prepareStatement(insertSQL)) {

                    // Add the first record to the batch.
                    addStudent(preparedStatement, 201, "Naveed", 21);

                    // Add the second record to the batch.
                    addStudent(preparedStatement, 202, "Aisha", 20);

                    // Add the third record to the batch.
                    addStudent(preparedStatement, 203, "Rahul", 22);

                    // Execute all queued insert operations.
                    int[] updateCounts = preparedStatement.executeBatch();

                    System.out.println("\n--- Batch Execution Results ---");
                    System.out.println("Records submitted: " + updateCounts.length);

                    for (int i = 0; i < updateCounts.length; i++) {
                        System.out.println(
                                "Batch item " + (i + 1)
                                        + " update count: " + updateCounts[i]
                        );
                    }
                }

                // Commit the batch only after successful execution.
                connection.commit();
                System.out.println("\nBatch transaction committed successfully.");

            } catch (SQLException exception) {
                // Roll back the complete batch if an operation fails.
                try {
                    connection.rollback();
                    System.out.println("Batch transaction rolled back.");
                } catch (SQLException rollbackException) {
                    exception.addSuppressed(rollbackException);
                }
                throw exception;

            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nBatch processing demonstration completed.");
    }

    private static void addStudent(
            PreparedStatement statement,
            int id,
            String name,
            int age) throws SQLException {

        statement.setInt(1, id);
        statement.setString(2, name);
        statement.setInt(3, age);

        // Queue this parameter set for execution with the other batch items.
        statement.addBatch();
        System.out.println("Added to batch: " + name);
    }
}
