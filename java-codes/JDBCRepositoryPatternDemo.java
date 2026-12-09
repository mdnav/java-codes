import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Demonstrates a Repository abstraction over JDBC persistence.
 *
 * The application service depends on the StudentRepository interface rather
 * than directly depending on SQL or a concrete JDBC implementation.
 *
 * Architecture:
 * Main -> StudentService -> StudentRepository (interface)
 *                         -> JdbcStudentRepository (implementation)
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
public class JDBCRepositoryPatternDemo {

    private static final String DB_URL = System.getenv().getOrDefault(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = System.getenv().getOrDefault("DB_USER", "root");
    private static final String DB_PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "");

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            StudentRepository repository = new JdbcStudentRepository(connection);
            StudentService service = new StudentService(repository);

            Student created = service.register("Meera Rao", "meera@example.com");
            System.out.println("Created: " + created);

            Optional<Student> found = service.findById(created.getId());
            found.ifPresent(student -> System.out.println("Found: " + student));

            service.updateEmail(created.getId(), "meera.rao@example.com");
            System.out.println("After update: " + service.findById(created.getId()).orElseThrow());

            System.out.println("\nAll students:");
            service.findAll().forEach(System.out::println);

            service.delete(created.getId());
            System.out.println("Student deleted.");

        } catch (SQLException | IllegalArgumentException e) {
            System.err.println("Operation failed: " + e.getMessage());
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

        private int getId() {
            return id;
        }

        private String getName() {
            return name;
        }

        private String getEmail() {
            return email;
        }

        @Override
        public String toString() {
            return "Student{id=" + id + ", name='" + name + "', email='" + email + "'}";
        }
    }

    /**
     * Repository contract: describes available persistence operations
     * without exposing SQL or JDBC implementation details.
     */
    private interface StudentRepository {
        int save(Student student) throws SQLException;

        Optional<Student> findById(int id) throws SQLException;

        List<Student> findAll() throws SQLException;

        boolean emailExists(String email) throws SQLException;

        boolean updateEmail(int id, String email) throws SQLException;

        boolean deleteById(int id) throws SQLException;
    }

    /**
     * JDBC implementation of the repository contract.
     * This is the only class that contains SQL statements.
     */
    private static class JdbcStudentRepository implements StudentRepository {
        private final Connection connection;

        private JdbcStudentRepository(Connection connection) {
            this.connection = connection;
        }

        @Override
        public int save(Student student) throws SQLException {
            String sql = "INSERT INTO students (name, email) VALUES (?, ?)";

            try (PreparedStatement statement = connection.prepareStatement(
                    sql, PreparedStatement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, student.getName());
                statement.setString(2, student.getEmail());
                statement.executeUpdate();

                try (ResultSet keys = statement.getGeneratedKeys()) {
                    if (keys.next()) {
                        return keys.getInt(1);
                    }
                }
            }

            throw new SQLException("Insert completed without returning a generated ID.");
        }

        @Override
        public Optional<Student> findById(int id) throws SQLException {
            String sql = "SELECT id, name, email FROM students WHERE id = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);

                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next()
                            ? Optional.of(map(resultSet))
                            : Optional.empty();
                }
            }
        }

        @Override
        public List<Student> findAll() throws SQLException {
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

        @Override
        public boolean emailExists(String email) throws SQLException {
            String sql = "SELECT 1 FROM students WHERE email = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, email);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        }

        @Override
        public boolean updateEmail(int id, String email) throws SQLException {
            String sql = "UPDATE students SET email = ? WHERE id = ?";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, email);
                statement.setInt(2, id);
                return statement.executeUpdate() == 1;
            }
        }

        @Override
        public boolean deleteById(int id) throws SQLException {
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

    // Application service depends only on the repository interface.
    private static class StudentService {
        private final StudentRepository repository;

        private StudentService(StudentRepository repository) {
            this.repository = repository;
        }

        private Student register(String name, String email) throws SQLException {
            String cleanName = requireText(name, "Name");
            String cleanEmail = validateEmail(email);

            if (repository.emailExists(cleanEmail)) {
                throw new IllegalArgumentException("Email is already registered.");
            }

            int id = repository.save(new Student(0, cleanName, cleanEmail));
            return new Student(id, cleanName, cleanEmail);
        }

        private Optional<Student> findById(int id) throws SQLException {
            requireValidId(id);
            return repository.findById(id);
        }

        private List<Student> findAll() throws SQLException {
            return repository.findAll();
        }

        private void updateEmail(int id, String email) throws SQLException {
            requireValidId(id);
            String cleanEmail = validateEmail(email);

            Student existing = repository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("Student not found."));

            if (!existing.getEmail().equals(cleanEmail)
                    && repository.emailExists(cleanEmail)) {
                throw new IllegalArgumentException("Email is already assigned to another student.");
            }

            if (!repository.updateEmail(id, cleanEmail)) {
                throw new IllegalArgumentException("Student email was not updated.");
            }
        }

        private void delete(int id) throws SQLException {
            requireValidId(id);

            if (!repository.deleteById(id)) {
                throw new IllegalArgumentException("Student not found.");
            }
        }

        private String requireText(String value, String field) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(field + " cannot be empty.");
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
}
