import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

public class JDBCExceptionHandlingDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Exception Handling Demo ===");

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            createTable(connection);

            // 1. Demonstrate a successful database operation.
            System.out.println("\n--- Successful Operation ---");
            insertStudent(connection, 401, "Naveed");
            System.out.println("Student inserted successfully.");

            // 2. Trigger a primary-key constraint violation.
            System.out.println("\n--- Constraint Violation ---");
            try {
                insertStudent(connection, 401, "Duplicate Student");
            } catch (SQLException exception) {
                printSQLException(exception);
            }

            // 3. Demonstrate handling an invalid SQL statement.
            System.out.println("\n--- SQL Syntax / Table Error ---");
            try (Statement statement = connection.createStatement()) {
                statement.executeQuery("SELECT * FROM table_that_does_not_exist");
            } catch (SQLException exception) {
                printSQLException(exception);
            }

            // 4. Demonstrate exception chaining with next exceptions.
            System.out.println("\n--- SQLException Chain ---");
            demonstrateExceptionChain();

        } catch (SQLException exception) {
            System.out.println("\nCould not connect to or use the database.");
            printSQLException(exception);
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        // 5. Demonstrate a connection failure separately.
        System.out.println("\n--- Connection Failure Handling ---");
        demonstrateConnectionFailure();

        System.out.println("\nJDBC exception handling demonstration completed.");
    }

    private static void createTable(Connection connection)
            throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS exception_students (
                    id INT PRIMARY KEY,
                    name VARCHAR(100) NOT NULL
                )
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void insertStudent(
            Connection connection, int id, String name) throws SQLException {
        String sql = "INSERT INTO exception_students (id, name) VALUES (?, ?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, id);
            statement.setString(2, name);
            statement.executeUpdate();
        }
    }

    private static void printSQLException(SQLException exception) {
        System.out.println("Exception type: "
                + exception.getClass().getSimpleName());
        System.out.println("Message: " + exception.getMessage());
        System.out.println("SQLState: " + exception.getSQLState());
        System.out.println("Vendor error code: " + exception.getErrorCode());

        // SQLExceptions can be linked together by JDBC drivers.
        SQLException next = exception.getNextException();
        int index = 1;

        while (next != null) {
            System.out.println("Next exception " + index + ": "
                    + next.getMessage());
            System.out.println("Next SQLState: " + next.getSQLState());
            next = next.getNextException();
            index++;
        }
    }

    private static void demonstrateExceptionChain() {
        SQLException first = new SQLException(
                "First database error", "HY000", 1000);
        SQLException second = new SQLException(
                "Related database error", "23000", 1001);

        first.setNextException(second);
        printSQLException(first);
    }

    private static void demonstrateConnectionFailure() {
        // This deliberately uses an invalid port to illustrate connection errors.
        String invalidUrl = "jdbc:mysql://localhost:1/college_db";

        try (Connection ignored =
                     DriverManager.getConnection(invalidUrl, USER, PASSWORD)) {
            System.out.println("Unexpectedly connected to the test URL.");
        } catch (SQLException exception) {
            System.out.println("Connection attempt failed as expected.");
            printSQLException(exception);
        }
    }
}
