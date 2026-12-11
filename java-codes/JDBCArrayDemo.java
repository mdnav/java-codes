import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Array;

/**
 * Demonstrates JDBC SQL ARRAY values using PostgreSQL.
 *
 * This example creates a PostgreSQL text[] column, inserts an array using
 * Connection.createArrayOf(), and reads it back with ResultSet.getArray().
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 *
 * Note: SQL ARRAY support is database-specific. MySQL does not support
 * PostgreSQL-style SQL array columns; use a database/driver that supports
 * JDBC Array for this demonstration.
 */
public class JDBCArrayDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "jdbc_array_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createTable(connection);
            insertStudentWithSkills(connection, 1, "Aarav",
                    new String[]{"Java", "SQL", "Spring Boot"});
            displayStudents(connection);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createTable(Connection connection) throws SQLException {
        String sql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "id INTEGER PRIMARY KEY, "
                + "name VARCHAR(100) NOT NULL, "
                + "skills TEXT[] NOT NULL"
                + ")";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void insertStudentWithSkills(
            Connection connection, int id, String name, String[] skills)
            throws SQLException {

        String sql = "INSERT INTO " + TABLE_NAME
                + " (id, name, skills) VALUES (?, ?, ?) "
                + "ON CONFLICT (id) DO UPDATE SET "
                + "name = EXCLUDED.name, skills = EXCLUDED.skills";

        Array sqlArray = connection.createArrayOf("text", skills);

        try {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);
                statement.setString(2, name);
                statement.setArray(3, sqlArray);

                int affectedRows = statement.executeUpdate();
                System.out.println("Rows inserted or updated: " + affectedRows);
            }
        } finally {
            sqlArray.free();
        }
    }

    private static void displayStudents(Connection connection) throws SQLException {
        String sql = "SELECT id, name, skills FROM " + TABLE_NAME + " ORDER BY id";

        System.out.println("\nStudents and their skills:");

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {

            while (resultSet.next()) {
                Array sqlArray = resultSet.getArray("skills");

                try {
                    Object values = sqlArray.getArray();
                    Object[] skills = (Object[]) values;

                    System.out.print("ID: " + resultSet.getInt("id"));
                    System.out.print(" | Name: " + resultSet.getString("name"));
                    System.out.print(" | Skills: ");

                    for (int i = 0; i < skills.length; i++) {
                        System.out.print(skills[i]);
                        if (i < skills.length - 1) {
                            System.out.print(", ");
                        }
                    }
                    System.out.println();
                } finally {
                    sqlArray.free();
                }
            }
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Insert a second student with a different set of skills.
 * 2. Try an integer array using createArrayOf("integer", values).
 * 3. Explore Array.getBaseType(), getBaseTypeName(), and getResultSet().
 *
 * Notes:
 * - java.sql.Array represents an SQL ARRAY value.
 * - Connection.createArrayOf() creates a driver-specific SQL array value.
 * - ResultSet.getArray() retrieves an array column.
 * - Call Array.free() when finished with the SQL Array.
 * - SQL array support and type names vary by database and JDBC driver.
 * - For databases without SQL ARRAY support, model collections using a
 *   related child table or an appropriate database-specific JSON type.
 */
