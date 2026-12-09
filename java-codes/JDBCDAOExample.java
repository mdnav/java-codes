import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Demonstrates the Data Access Object (DAO) pattern with JDBC.
 *
 * The DAO separates SQL and persistence logic from application logic.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create a database named college_db.
 * 3. Set DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Example table:
 * CREATE TABLE students (
 *     id INT PRIMARY KEY AUTO_INCREMENT,
 *     name VARCHAR(100) NOT NULL,
 *     email VARCHAR(150) NOT NULL UNIQUE
 * );
 */
public class JDBCDAOExample {

    private static final String DB_URL = System.getenv().getOrDefault(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = System.getenv().getOrDefault("DB_USER", "root");
    private static final String DB_PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "");

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            StudentDAO studentDAO = new StudentDAO(connection);

            // Create
            Student newStudent = new Student(0, "Asha Kumar", "asha@example.com");
            int generatedId = studentDAO.addStudent(newStudent);
            System.out.println("Created student with ID: " + generatedId);

            // Read one
            studentDAO.findStudentById(generatedId).ifPresentOrElse(
                    student -> System.out.println("Found: " + student),
                    () -> System.out.println("Student not found.")
            );

            // Update
            boolean updated = studentDAO.updateStudentEmail(
                    generatedId, "asha.kumar@example.com"
            );
            System.out.println("Updated: " + updated);

            // Read all
            System.out.println("\nAll students:");
            for (Student student : studentDAO.findAllStudents()) {
                System.out.println(student);
            }

            // Delete
            boolean deleted = studentDAO.deleteStudent(generatedId);
            System.out.println("Deleted: " + deleted);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    // Model: represents one student record.
    private static class Student {
        private final int id;
        private final String name;
        private final String email;

        private Student(int id, String name, String email) {
            this.id = id;
            this.name = name;
            this.email = email;
        }

        @Override
        public String toString() {
            return "Student{id=" + id + ", name='" + name + "', email='" + email + "'}";
        }
    }

    // DAO: owns all SQL statements and database persistence operations.
    private static class StudentDAO {
        private final Connection connection;

        private StudentDAO(Connection connection) {
            this.connection = connection;
        }

        private int addStudent(Student student) throws SQLException {
            String sql = "INSERT INTO students (name, email) VALUES (?, ?)";

            try (PreparedStatement statement = connection.prepareStatement(
                    sql, PreparedStatement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, student.name);
                statement.setString(2, student.email);
                statement.executeUpdate();

                try (ResultSet keys = statement.getGeneratedKeys()) {
                    if (keys.next()) {
                        return keys.getInt(1);
                    }
                }
            }

            throw new SQLException("Insert succeeded but no generated student ID was returned.");
        }

        private java.util.Optional<Student> findStudentById(int id) throws SQLException {
            String sql = "SELECT id, name, email FROM students WHERE id = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);

                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next()) {
                        return java.util.Optional.of(mapStudent(resultSet));
                    }
                }
            }

            return java.util.Optional.empty();
        }

        private List<Student> findAllStudents() throws SQLException {
            String sql = "SELECT id, name, email FROM students ORDER BY id";
            List<Student> students = new ArrayList<>();

            try (PreparedStatement statement = connection.prepareStatement(sql);
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    students.add(mapStudent(resultSet));
                }
            }

            return students;
        }

        private boolean updateStudentEmail(int id, String newEmail) throws SQLException {
            String sql = "UPDATE students SET email = ? WHERE id = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, newEmail);
                statement.setInt(2, id);
                return statement.executeUpdate() == 1;
            }
        }

        private boolean deleteStudent(int id) throws SQLException {
            String sql = "DELETE FROM students WHERE id = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);
                return statement.executeUpdate() == 1;
            }
        }

        private Student mapStudent(ResultSet resultSet) throws SQLException {
            return new Student(
                    resultSet.getInt("id"),
                    resultSet.getString("name"),
                    resultSet.getString("email")
            );
        }
    }
}
