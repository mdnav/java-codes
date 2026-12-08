import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

public class JDBCConnectionManagementDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Connection Management Demo ===");

        // 1. Establish a database connection.
        Connection connection = null;

        try {
            connection = DriverManager.getConnection(URL, USER, PASSWORD);
            System.out.println("\n--- Connection Lifecycle ---");
            System.out.println("Connection established.");
            System.out.println("Is connection closed? " + connection.isClosed());

            // 2. Check whether the connection is valid.
            System.out.println("Is connection valid? " + connection.isValid(3));

            // 3. Inspect and manage auto-commit mode.
            System.out.println("\n--- Auto-Commit Management ---");
            boolean originalAutoCommit = connection.getAutoCommit();
            System.out.println("Original auto-commit: " + originalAutoCommit);

            connection.setAutoCommit(false);
            System.out.println("Auto-commit after disabling: "
                    + connection.getAutoCommit());

            // Execute a harmless query as part of the transaction.
            try (Statement statement = connection.createStatement()) {
                statement.executeQuery("SELECT 1");
            }

            connection.commit();
            System.out.println("Transaction committed.");

            connection.setAutoCommit(originalAutoCommit);
            System.out.println("Auto-commit restored: "
                    + connection.getAutoCommit());

            // 4. Read connection metadata.
            System.out.println("\n--- Connection Information ---");
            System.out.println("Catalog: " + connection.getCatalog());
            System.out.println("Transaction isolation: "
                    + connection.getTransactionIsolation());
            System.out.println("Read-only: " + connection.isReadOnly());

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());

            if (connection != null) {
                try {
                    connection.rollback();
                    System.out.println("Pending transaction rolled back.");
                } catch (SQLException rollbackException) {
                    exception.addSuppressed(rollbackException);
                }
            }

            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");

        } finally {
            // 5. Close manually when not using try-with-resources.
            if (connection != null) {
                try {
                    connection.close();
                    System.out.println("\nConnection closed.");
                    System.out.println("Is connection closed now? "
                            + connection.isClosed());
                } catch (SQLException exception) {
                    System.out.println("Could not close connection: "
                            + exception.getMessage());
                }
            }
        }

        // 6. Recommended approach: try-with-resources closes automatically.
        System.out.println("\n--- Try-with-Resources ---");
        try (Connection automaticConnection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            System.out.println("Second connection established.");
            System.out.println("Connection valid: "
                    + automaticConnection.isValid(3));

        } catch (SQLException exception) {
            System.out.println("Automatic connection example failed: "
                    + exception.getMessage());
        }

        System.out.println("Try-with-resources closed its connection automatically.");
        System.out.println("\nConnection management demonstration completed.");
    }
}
