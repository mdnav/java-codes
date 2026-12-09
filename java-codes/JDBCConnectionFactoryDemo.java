import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * Demonstrates the Factory design pattern for creating JDBC connections.
 *
 * Application classes depend on a centralized connection factory instead
 * of repeating DriverManager configuration throughout the application.
 *
 * Environment variables:
 *   DB_URL      (optional; defaults to a local MySQL database)
 *   DB_USER
 *   DB_PASSWORD
 *
 * Add MySQL Connector/J to the classpath before running.
 */
public class JDBCConnectionFactoryDemo {

    public static void main(String[] args) {
        try (Connection connection = DatabaseConnectionFactory.getConnection()) {
            System.out.println("Connection created by the factory.");
            System.out.println("Database: "
                    + connection.getMetaData().getDatabaseProductName());
            System.out.println("Version: "
                    + connection.getMetaData().getDatabaseProductVersion());

            StudentRepository repository = new JdbcStudentRepository(connection);
            System.out.println("Repository created and ready to use.");

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    /**
     * Centralized factory responsible for creating configured connections.
     * It creates a new connection per call; it is not a connection pool.
     */
    private static final class DatabaseConnectionFactory {
        private static final String DEFAULT_URL =
                "jdbc:mysql://localhost:3306/college_db?connectTimeout=5000&socketTimeout=10000";

        private DatabaseConnectionFactory() {
            // Utility class: prevent instantiation.
        }

        private static Connection getConnection() throws SQLException {
            String url = setting("DB_URL", DEFAULT_URL);
            String username = setting("DB_USER", "root");
            String password = setting("DB_PASSWORD", "");

            if (username.isBlank()) {
                throw new SQLException("DB_USER must be configured.");
            }
            if (password.isBlank()) {
                throw new SQLException("DB_PASSWORD must be configured.");
            }

            return DriverManager.getConnection(url, username, password);
        }

        private static String setting(String name, String defaultValue) {
            String value = System.getenv(name);
            return value == null || value.isBlank() ? defaultValue : value.trim();
        }
    }

    /**
     * A small repository contract. It receives a connection from the
     * application and does not create or own that connection.
     */
    private interface StudentRepository {
        boolean emailExists(String email) throws SQLException;
    }

    private static final class JdbcStudentRepository implements StudentRepository {
        private final Connection connection;

        private JdbcStudentRepository(Connection connection) {
            this.connection = connection;
        }

        @Override
        public boolean emailExists(String email) throws SQLException {
            String sql = "SELECT 1 FROM students WHERE email = ?";

            try (var statement = connection.prepareStatement(sql)) {
                statement.setString(1, email);

                try (var resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        }
    }
}

/*
 * Example environment setup:
 *
 * Windows PowerShell:
 *   $env:DB_URL = "jdbc:mysql://localhost:3306/college_db"
 *   $env:DB_USER = "root"
 *   $env:DB_PASSWORD = "your_password"
 *
 * macOS / Linux:
 *   export DB_URL="jdbc:mysql://localhost:3306/college_db"
 *   export DB_USER="root"
 *   export DB_PASSWORD="your_password"
 *
 * The students table used by the repository:
 *   CREATE TABLE students (
 *       id INT PRIMARY KEY AUTO_INCREMENT,
 *       name VARCHAR(100) NOT NULL,
 *       email VARCHAR(150) NOT NULL UNIQUE
 *   );
 */
