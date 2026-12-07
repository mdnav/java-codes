import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Scanner;

public class JDBCCRUDDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    private static final Scanner scanner = new Scanner(System.in);

    public static void main(String[] args) {
        System.out.println("=== JDBC Student CRUD Application ===");

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            createTable(connection);

            boolean running = true;
            while (running) {
                showMenu();
                int choice = readInt("Choose an option: ");

                switch (choice) {
                    case 1 -> createStudent(connection);
                    case 2 -> readStudents(connection);
                    case 3 -> updateStudent(connection);
                    case 4 -> deleteStudent(connection);
                    case 5 -> {
                        running = false;
                        System.out.println("Exiting application.");
                    }
                    default -> System.out.println("Invalid option. Try again.");
                }
            }

        } catch (SQLException exception) {
            System.out.println("Database error: " + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        } finally {
            scanner.close();
        }

        System.out.println("CRUD application closed.");
    }

    private static void createTable(Connection connection) throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS students (
                    id INT PRIMARY KEY AUTO_INCREMENT,
                    name VARCHAR(100) NOT NULL,
                    age INT NOT NULL
                )
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeUpdate();
            System.out.println("Students table is ready.");
        }
    }

    private static void showMenu() {
        System.out.println("\n--- Student Management Menu ---");
        System.out.println("1. Create student");
        System.out.println("2. View all students");
        System.out.println("3. Update student");
        System.out.println("4. Delete student");
        System.out.println("5. Exit");
    }

    // CREATE: insert a new student record.
    private static void createStudent(Connection connection) throws SQLException {
        String sql = "INSERT INTO students (name, age) VALUES (?, ?)";

        System.out.println("\n--- Create Student ---");
        String name = readText("Enter student name: ");
        int age = readInt("Enter student age: ");

        if (age <= 0) {
            System.out.println("Age must be greater than zero.");
            return;
        }

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, name);
            statement.setInt(2, age);

            int rows = statement.executeUpdate();
            System.out.println(rows > 0
                    ? "Student created successfully."
                    : "No student was created.");
        }
    }

    // READ: retrieve and display all student records.
    private static void readStudents(Connection connection) throws SQLException {
        String sql = "SELECT id, name, age FROM students ORDER BY id";

        System.out.println("\n--- Student Records ---");
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {

            boolean found = false;
            while (resultSet.next()) {
                found = true;
                System.out.println(
                        "ID: " + resultSet.getInt("id")
                                + ", Name: " + resultSet.getString("name")
                                + ", Age: " + resultSet.getInt("age")
                );
            }

            if (!found) {
                System.out.println("No student records found.");
            }
        }
    }

    // UPDATE: change a student's name and age using their ID.
    private static void updateStudent(Connection connection) throws SQLException {
        String sql = "UPDATE students SET name = ?, age = ? WHERE id = ?";

        System.out.println("\n--- Update Student ---");
        int id = readInt("Enter student ID to update: ");
        String name = readText("Enter new name: ");
        int age = readInt("Enter new age: ");

        if (age <= 0) {
            System.out.println("Age must be greater than zero.");
            return;
        }

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, name);
            statement.setInt(2, age);
            statement.setInt(3, id);

            int rows = statement.executeUpdate();
            System.out.println(rows > 0
                    ? "Student updated successfully."
                    : "No student found with that ID.");
        }
    }

    // DELETE: remove a student record using its ID.
    private static void deleteStudent(Connection connection) throws SQLException {
        String sql = "DELETE FROM students WHERE id = ?";

        System.out.println("\n--- Delete Student ---");
        int id = readInt("Enter student ID to delete: ");

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, id);

            int rows = statement.executeUpdate();
            System.out.println(rows > 0
                    ? "Student deleted successfully."
                    : "No student found with that ID.");
        }
    }

    private static int readInt(String prompt) {
        while (true) {
            System.out.print(prompt);
            String input = scanner.nextLine().trim();

            try {
                return Integer.parseInt(input);
            } catch (NumberFormatException exception) {
                System.out.println("Please enter a valid whole number.");
            }
        }
    }

    private static String readText(String prompt) {
        while (true) {
            System.out.print(prompt);
            String input = scanner.nextLine().trim();

            if (!input.isEmpty()) {
                return input;
            }

            System.out.println("This field cannot be empty.");
        }
    }
}
