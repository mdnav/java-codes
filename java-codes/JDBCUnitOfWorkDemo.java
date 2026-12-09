import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Demonstrates the Unit of Work concept with a JDBC transaction.
 *
 * Multiple repository-style operations are grouped into one transaction.
 * Either every operation commits, or the transaction is rolled back.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db and run:
 *
 * CREATE TABLE departments (
 *     id INT PRIMARY KEY,
 *     name VARCHAR(100) NOT NULL
 * ) ENGINE=InnoDB;
 *
 * CREATE TABLE students (
 *     id INT PRIMARY KEY AUTO_INCREMENT,
 *     name VARCHAR(100) NOT NULL,
 *     email VARCHAR(150) NOT NULL UNIQUE,
 *     department_id INT NOT NULL,
 *     CONSTRAINT fk_student_department
 *         FOREIGN KEY (department_id) REFERENCES departments(id)
 * ) ENGINE=InnoDB;
 *
 * Insert a department before running:
 * INSERT INTO departments (id, name) VALUES (1, 'Computer Science');
 *
 * Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 */
public class JDBCUnitOfWorkDemo {

    private static final String DB_URL = System.getenv().getOrDefault(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = System.getenv().getOrDefault("DB_USER", "root");
    private static final String DB_PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "");

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            StudentUnitOfWork unitOfWork = new StudentUnitOfWork(connection);

            // Set to true to simulate a failure after the student insert.
            boolean simulateFailure = false;

            try {
                int studentId = unitOfWork.registerStudent(
                        "Ananya Sharma",
                        "ananya@example.com",
                        1,
                        simulateFailure
                );
                System.out.println("Transaction committed. New student ID: " + studentId);
            } catch (SQLException e) {
                System.err.println("Registration transaction failed: " + e.getMessage());
                System.err.println("SQLState: " + e.getSQLState());
            }

        } catch (SQLException e) {
            System.err.println("Could not open database connection: " + e.getMessage());
        }
    }

    /**
     * Unit of Work coordinates all database changes that belong to
     * one logical business operation.
     */
    private static class StudentUnitOfWork {
        private final Connection connection;

        private StudentUnitOfWork(Connection connection) {
            this.connection = connection;
        }

        private int registerStudent(
                String name,
                String email,
                int departmentId,
                boolean simulateFailure) throws SQLException {

            boolean originalAutoCommit = connection.getAutoCommit();

            try {
                connection.setAutoCommit(false);

                validateDepartment(departmentId);
                int studentId = insertStudent(name, email, departmentId);

                if (simulateFailure) {
                    throw new SQLException("Simulated failure after student insert.");
                }

                insertRegistrationAudit(studentId, "STUDENT_REGISTERED");

                connection.commit();
                return studentId;

            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                    System.err.println("All transaction changes rolled back.");
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;

            } finally {
                try {
                    connection.setAutoCommit(originalAutoCommit);
                } catch (SQLException resetError) {
                    // Closing the connection is still handled by the caller.
                    System.err.println("Warning: could not restore auto-commit: "
                            + resetError.getMessage());
                }
            }
        }

        private void validateDepartment(int departmentId) throws SQLException {
            String sql = "SELECT 1 FROM departments WHERE id = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, departmentId);

                try (var resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        throw new SQLException(
                                "Department " + departmentId + " does not exist."
                        );
                    }
                }
            }
        }

        private int insertStudent(String name, String email, int departmentId)
                throws SQLException {
            String sql = "INSERT INTO students (name, email, department_id) "
                    + "VALUES (?, ?, ?)";

            try (PreparedStatement statement = connection.prepareStatement(
                    sql, PreparedStatement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, name);
                statement.setString(2, email);
                statement.setInt(3, departmentId);
                statement.executeUpdate();

                try (var keys = statement.getGeneratedKeys()) {
                    if (keys.next()) {
                        return keys.getInt(1);
                    }
                }
            }

            throw new SQLException("Student insert did not return a generated ID.");
        }

        private void insertRegistrationAudit(int studentId, String event)
                throws SQLException {
            // Create this table before running the example.
            String sql = "INSERT INTO student_audit (student_id, event_name) VALUES (?, ?)";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, studentId);
                statement.setString(2, event);
                statement.executeUpdate();
            }
        }
    }
}

/*
 * Additional setup for the audit table:
 *
 * CREATE TABLE student_audit (
 *     id INT PRIMARY KEY AUTO_INCREMENT,
 *     student_id INT NOT NULL,
 *     event_name VARCHAR(100) NOT NULL,
 *     created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
 *     CONSTRAINT fk_audit_student
 *         FOREIGN KEY (student_id) REFERENCES students(id)
 * ) ENGINE=InnoDB;
 *
 * Learning exercise:
 * 1. Run with simulateFailure = false and verify both rows are inserted.
 * 2. Run with simulateFailure = true and verify neither row remains.
 * 3. Try registering an email that already exists and observe the rollback.
 */
