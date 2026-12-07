import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

public class JDBCConnectionDemo {

    // Update these values to match your local MySQL configuration.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== Java JDBC Connection Demo ===");

        // JDBC uses a database URL, username, and password to connect.
        // The MySQL Connector/J driver must be added to the project classpath.
        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            System.out.println("Database connection successful!");

            // Database metadata provides information about the connection.
            System.out.println("Database: "
                    + connection.getMetaData().getDatabaseProductName());
            System.out.println("Database version: "
                    + connection.getMetaData().getDatabaseProductVersion());
            System.out.println("JDBC URL: " + connection.getMetaData().getURL());

        } catch (SQLException exception) {
            System.out.println("Database connection failed.");
            System.out.println("Reason: " + exception.getMessage());
            System.out.println("\nCheck the following:");
            System.out.println("1. MySQL server is running.");
            System.out.println("2. The database 'college_db' exists.");
            System.out.println("3. The JDBC URL, username, and password are correct.");
            System.out.println("4. MySQL Connector/J is included in the classpath.");
        }

        // try-with-resources automatically closes the connection.
        System.out.println("\nJDBC connection demonstration completed.");
    }
}
