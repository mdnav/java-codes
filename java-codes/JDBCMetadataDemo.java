import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;

public class JDBCMetadataDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Metadata Demo ===");

        String createTableSQL = """
                CREATE TABLE IF NOT EXISTS metadata_students (
                    id INT PRIMARY KEY AUTO_INCREMENT,
                    name VARCHAR(100) NOT NULL,
                    age INT NOT NULL,
                    marks DECIMAL(5, 2)
                )
                """;

        String insertSQL = """
                INSERT INTO metadata_students (name, age, marks)
                VALUES ('Naveed', 21, 92.50)
                ON DUPLICATE KEY UPDATE name = VALUES(name)
                """;

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate(createTableSQL);
                statement.executeUpdate(insertSQL);
            }

            // 1. DatabaseMetaData describes the database and JDBC driver.
            System.out.println("\n--- DatabaseMetaData ---");
            DatabaseMetaData databaseMetaData = connection.getMetaData();

            System.out.println("Database product: "
                    + databaseMetaData.getDatabaseProductName());
            System.out.println("Database version: "
                    + databaseMetaData.getDatabaseProductVersion());
            System.out.println("Driver name: "
                    + databaseMetaData.getDriverName());
            System.out.println("Driver version: "
                    + databaseMetaData.getDriverVersion());
            System.out.println("JDBC URL: " + databaseMetaData.getURL());
            System.out.println("Username: " + databaseMetaData.getUserName());

            // 2. List tables in the current database.
            System.out.println("\n--- Tables in Current Database ---");
            try (ResultSet tables = databaseMetaData.getTables(
                    connection.getCatalog(), null, "%", new String[]{"TABLE"})) {

                while (tables.next()) {
                    System.out.println("Table: " + tables.getString("TABLE_NAME"));
                }
            }

            // 3. Inspect columns using DatabaseMetaData.
            System.out.println("\n--- Column Details ---");
            try (ResultSet columns = databaseMetaData.getColumns(
                    connection.getCatalog(), null, "metadata_students", "%")) {

                while (columns.next()) {
                    System.out.println(
                            "Column: " + columns.getString("COLUMN_NAME")
                                    + ", Type: " + columns.getString("TYPE_NAME")
                                    + ", Nullable: "
                                    + (columns.getInt("NULLABLE") == DatabaseMetaData.columnNullable
                                            ? "Yes" : "No")
                    );
                }
            }

            // 4. Inspect primary-key columns.
            System.out.println("\n--- Primary Key ---");
            try (ResultSet primaryKeys = databaseMetaData.getPrimaryKeys(
                    connection.getCatalog(), null, "metadata_students")) {

                while (primaryKeys.next()) {
                    System.out.println("Primary key column: "
                            + primaryKeys.getString("COLUMN_NAME"));
                }
            }

            // 5. ResultSetMetaData describes columns returned by a query.
            System.out.println("\n--- ResultSetMetaData ---");
            String selectSQL =
                    "SELECT id, name, age, marks FROM metadata_students";

            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery(selectSQL)) {

                ResultSetMetaData resultMetaData = resultSet.getMetaData();

                for (int i = 1; i <= resultMetaData.getColumnCount(); i++) {
                    System.out.println(
                            "Column " + i
                                    + ": " + resultMetaData.getColumnLabel(i)
                                    + ", Type: " + resultMetaData.getColumnTypeName(i)
                                    + ", Display size: "
                                    + resultMetaData.getColumnDisplaySize(i)
                    );
                }
            }

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nMetadata demonstration completed.");
    }
}
