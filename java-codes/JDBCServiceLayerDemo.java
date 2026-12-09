import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Demonstrates a simple layered JDBC architecture:
 *
 * Main (presentation) -> StudentService (business rules) -> StudentDAO (SQL)
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db and table:
 *
 * CREATE TABLE students (
 *     id INT PRIMARY KEY AUTO_INCREMENT,
 *     name VARCHAR(100) NOT NULL,
 *     email VARCHAR(150) NOT NULL UNIQUE
 * );
 *
 * Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 */
public class JDBCServiceLayerDemo {

    private static final String DB_URL = System.getenv().getOrDefault(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = System.getenv().getOrDefault("DB_USER", "root");
    private static final String DB_PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "");

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            StudentDAO dao = new StudentDAO(connection);
            StudentService service = new StudentService(dao);

            // Presentation layer calls the service, not SQL directly.
            Student created = service.registerStudent("Ravi Kumar", "ravi@example.com");
            System.out.println("Registered: " + created);

            Student found = service.getStudent(created.id);
            System.out.println("Retrieved: " + found);

            Student updated = service.changeEmail(created.id, "ravi.kumar@example.com");
            System.out.println("Updated: " + updated);

            System.out.println("\nStudent directory:");
            for (Student student : service.listStudents()) {
                System.out.println(student);
            }

            service.removeStudent(created.id);
            System.out.println("Student removed.");

        } catch (SQLException | IllegalArgumentException e) {
            System.err.println("Application operation failed: " + e.getMessage());
        }
    }

    // Domain model.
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

    // Business layer: validates input and coordinates application operations.
    private static class StudentService {
        private final StudentDAO studentDAO;

        private StudentService(StudentDAO studentDAO) {
            this.studentDAO = studentDAO;
        }

        private Student registerStudent(String name, String email) throws SQLException {
            String validName = requireText(name, "Name");
            String validEmail = validateEmail(email);

            if (studentDAO.emailExists(validEmail)) {
                throw new IllegalArgumentException("A student with this email already exists.");
            }

            int id = studentDAO.insert(validName, validEmail);
            return new Student(id, validName, validEmail);
        }

        private Student getStudent(int id) throws SQLException {
            requireValidId(id);
            Student student = studentDAO.findById(id);

            if (student == null) {
                throw new IllegalArgumentException("Student with ID " + id + " was not found.");
            }

            return student;
        }

        private Student changeEmail(int id, String email) throws SQLException {
            requireValidId(id);
            String validEmail = validateEmail(email);

            Student existing = getStudent(id);
            if (!existing.email.equals(validEmail) && studentDAO.emailExists(validEmail)) {
                throw new IllegalArgumentException("Email is already assigned to another student.");
            }

            if (!studentDAO.updateEmail(id, validEmail)) {
                throw new IllegalArgumentException("Student could not be updated.");
            }

            return new Student(id, existing.name, validEmail);
        }

        private List<Student> listStudents() throws SQLException {
            return studentDAO.findAll();
        }

        private void removeStudent(int id) throws SQLException {
            requireValidId(id);

            if (!studentDAO.delete(id)) {
                throw new IllegalArgumentException("Student with ID " + id + " was not found.");
            }
        }

        private String requireText(String value, String fieldName) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(fieldName + " cannot be empty.");
            }
            return value.trim();
        }

        private String validateEmail(String email) {
            String value = requireText(email, "Email");
            if (!value.matches("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")) {
                throw new IllegalArgumentException("Enter a valid email address.");
            }
            return value;
        }

        private void requireValidId(int id) {
            if (id <= 0) {
                throw new IllegalArgumentException("Student ID must be positive.");
            }
        }
    }

    // Persistence layer: contains SQL and maps database rows to domain objects.
    private static class StudentDAO {
        private final Connection connection;

        private StudentDAO(Connection connection) {
            this.connection = connection;
        }

        private int insert(String name, String email) throws SQLException {
            String sql = "INSERT INTO students (name, email) VALUES (?, ?)";

            try (PreparedStatement statement = connection.prepareStatement(
                    sql, PreparedStatement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, name);
                statement.setString(2, email);
                statement.executeUpdate();

                try (ResultSet keys = statement.getGeneratedKeys()) {
                    if (keys.next()) {
                        return keys.getInt(1);
                    }
                }
            }

            throw new SQLException("No generated student ID was returned.");
        }

        private Student findById(int id) throws SQLException {
            String sql = "SELECT id, name, email FROM students WHERE id = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);

                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next() ? map(resultSet) : null;
                }
            }
        }

        private List<Student> findAll() throws SQLException {
            List<Student> students = new ArrayList<>();
            String sql = "SELECT id, name, email FROM students ORDER BY id";

            try (PreparedStatement statement = connection.prepareStatement(sql);
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    students.add(map(resultSet));
                }
            }

            return students;
        }

        private boolean emailExists(String email) throws SQLException {
            String sql = "SELECT 1 FROM students WHERE email = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, email);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        }

        private boolean updateEmail(int id, String email) throws SQLException {
            String sql = "UPDATE students SET email = ? WHERE id = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, email);
                statement.setInt(2, id);
                return statement.executeUpdate() == 1;
            }
        }

        private boolean delete(int id) throws SQLException {
            String sql = "DELETE FROM students WHERE id = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);
                return statement.executeUpdate() == 1;
            }
        }

        private Student map(ResultSet resultSet) throws SQLException {
            return new Student(
                    resultSet.getInt("id"),
                    resultSet.getString("name"),
                    resultSet.getString("email")
            );
        }
    }
}
