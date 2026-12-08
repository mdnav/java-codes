import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

public class JDBCDateTimeDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Date and Time Demo ===");

        String createTableSQL = """
                CREATE TABLE IF NOT EXISTS jdbc_datetime_events (
                    id INT PRIMARY KEY,
                    event_name VARCHAR(100) NOT NULL,
                    event_date DATE NOT NULL,
                    event_time TIME NOT NULL,
                    created_at TIMESTAMP NOT NULL
                )
                """;

        String insertSQL = """
                INSERT INTO jdbc_datetime_events
                    (id, event_name, event_date, event_time, created_at)
                VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    event_name = VALUES(event_name),
                    event_date = VALUES(event_date),
                    event_time = VALUES(event_time),
                    created_at = VALUES(created_at)
                """;

        String selectSQL = """
                SELECT id, event_name, event_date, event_time, created_at
                FROM jdbc_datetime_events
                WHERE id = ?
                """;

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate(createTableSQL);
            }

            // Java Time API values.
            LocalDate eventDate = LocalDate.of(2026, 12, 8);
            LocalTime eventTime = LocalTime.of(14, 30, 0);
            LocalDateTime createdAt =
                    LocalDateTime.of(2026, 12, 8, 14, 30, 0);

            System.out.println("\n--- Java Time API Values ---");
            System.out.println("LocalDate: " + eventDate);
            System.out.println("LocalTime: " + eventTime);
            System.out.println("LocalDateTime: " + createdAt);

            // Convert Java Time API values into JDBC date/time values.
            Date sqlDate = Date.valueOf(eventDate);
            Time sqlTime = Time.valueOf(eventTime);
            Timestamp sqlTimestamp = Timestamp.valueOf(createdAt);

            // Insert the values with PreparedStatement.
            try (PreparedStatement insert =
                         connection.prepareStatement(insertSQL)) {
                insert.setInt(1, 501);
                insert.setString(2, "Java JDBC Date-Time Demo");
                insert.setDate(3, sqlDate);
                insert.setTime(4, sqlTime);
                insert.setTimestamp(5, sqlTimestamp);

                int rows = insert.executeUpdate();
                System.out.println("\nRows inserted or updated: " + rows);
            }

            // Retrieve SQL date/time values from the database.
            try (PreparedStatement select =
                         connection.prepareStatement(selectSQL)) {
                select.setInt(1, 501);

                try (ResultSet resultSet = select.executeQuery()) {
                    if (resultSet.next()) {
                        System.out.println("\n--- Retrieved SQL Values ---");
                        System.out.println("Event: "
                                + resultSet.getString("event_name"));
                        System.out.println("SQL DATE: "
                                + resultSet.getDate("event_date"));
                        System.out.println("SQL TIME: "
                                + resultSet.getTime("event_time"));
                        System.out.println("SQL TIMESTAMP: "
                                + resultSet.getTimestamp("created_at"));

                        // Convert retrieved JDBC values back to Java Time API.
                        LocalDate retrievedDate =
                                resultSet.getDate("event_date").toLocalDate();
                        LocalTime retrievedTime =
                                resultSet.getTime("event_time").toLocalTime();
                        LocalDateTime retrievedDateTime =
                                resultSet.getTimestamp("created_at").toLocalDateTime();

                        System.out.println("\n--- Converted Java Time Values ---");
                        System.out.println("LocalDate: " + retrievedDate);
                        System.out.println("LocalTime: " + retrievedTime);
                        System.out.println("LocalDateTime: " + retrievedDateTime);
                    } else {
                        System.out.println("No event found.");
                    }
                }
            }

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nJDBC date and time demonstration completed.");
    }
}
