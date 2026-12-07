import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;

public class JDBCStoredProcedureDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Stored Procedure Demo ===");

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            createSampleTable(connection);
            createStoredProcedures(connection);

            // 1. Call a procedure with an IN parameter.
            System.out.println("\n--- Stored Procedure with IN Parameter ---");
            try (CallableStatement statement =
                         connection.prepareCall("{CALL GetStudentById(?)}")) {

                statement.setInt(1, 301);

                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next()) {
                        System.out.println("ID: " + resultSet.getInt("id"));
                        System.out.println("Name: " + resultSet.getString("name"));
                        System.out.println("Age: " + resultSet.getInt("age"));
                    } else {
                        System.out.println("No student found with ID 301.");
                    }
                }
            }

            // 2. Call a procedure with an OUT parameter.
            System.out.println("\n--- Stored Procedure with OUT Parameter ---");
            try (CallableStatement statement =
                         connection.prepareCall("{CALL CountStudents(?)}")) {

                statement.registerOutParameter(1, Types.INTEGER);
                statement.execute();

                int totalStudents = statement.getInt(1);
                System.out.println("Total students: " + totalStudents);
            }

            // 3. Call a procedure with both IN and OUT parameters.
            System.out.println("\n--- Stored Procedure with IN and OUT Parameters ---");
            try (CallableStatement statement =
                         connection.prepareCall("{CALL GetStudentName(?, ?)}")) {

                statement.setInt(1, 301);
                statement.registerOutParameter(2, Types.VARCHAR);
                statement.execute();

                String studentName = statement.getString(2);
                System.out.println("Student name: "
                        + (studentName == null ? "Not found" : studentName));
            }

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nStored procedure demonstration completed.");
    }

    private static void createSampleTable(Connection connection)
            throws SQLException {
        String createTableSQL = """
                CREATE TABLE IF NOT EXISTS procedure_students (
                    id INT PRIMARY KEY,
                    name VARCHAR(100) NOT NULL,
                    age INT NOT NULL
                )
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(createTableSQL);
        }

        String insertSQL = """
                INSERT INTO procedure_students (id, name, age)
                VALUES (301, 'Naveed', 21)
                ON DUPLICATE KEY UPDATE
                    name = VALUES(name),
                    age = VALUES(age)
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(insertSQL);
        }
    }

    private static void createStoredProcedures(Connection connection)
            throws SQLException {
        // MySQL accepts one CREATE PROCEDURE statement per execute call.
        String[] procedureSQL = {
                """
                CREATE PROCEDURE GetStudentById(IN studentId INT)
                BEGIN
                    SELECT id, name, age
                    FROM procedure_students
                    WHERE id = studentId;
                END
                """,
                """
                CREATE PROCEDURE CountStudents(OUT total INT)
                BEGIN
                    SELECT COUNT(*) INTO total
                    FROM procedure_students;
                END
                """,
                """
                CREATE PROCEDURE GetStudentName(
                    IN studentId INT,
                    OUT studentName VARCHAR(100)
                )
                BEGIN
                    SELECT MAX(name) INTO studentName
                    FROM procedure_students
                    WHERE id = studentId;
                END
                """
        };

        String[] procedureNames = {
                "GetStudentById",
                "CountStudents",
                "GetStudentName"
        };

        try (Statement statement = connection.createStatement()) {
            for (String procedureName : procedureNames) {
                statement.execute("DROP PROCEDURE IF EXISTS " + procedureName);
            }

            for (String sql : procedureSQL) {
                statement.execute(sql);
            }
        }
    }
}
