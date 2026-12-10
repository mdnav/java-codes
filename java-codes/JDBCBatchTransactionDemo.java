import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates combining JDBC batch processing with transaction management.
 *
 * All batch inserts are committed together when successful. If an operation
 * fails, the transaction is rolled back so partial changes are not retained.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * The demo creates its own table and uses InnoDB for transaction support.
 */
public class JDBCBatchTransactionDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "batch_transaction_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createTable(connection);

            // false: normal successful batch.
            // true: add a duplicate ID to deliberately trigger a constraint error.
            boolean simulateFailure = false;

            try {
                int[] results = insertBatchInTransaction(connection, simulateFailure);
                System.out.println("Transaction committed successfully.");
                System.out.println("Batch result entries: " + results.length);
                System.out.println("Rows currently in table: " + countRows(connection));
            } catch (SQLException e) {
                System.err.println("Batch transaction failed: " + e.getMessage());
                System.err.println("SQLState: " + e.getSQLState());
                System.out.println("Rows currently in table after failure: "
                        + countRows(connection));
            }

        } catch (SQLException e) {
            System.err.println("Database setup or connection failed: " + e.getMessage());
        }
    }

    private static void createTable(Connection connection) throws SQLException {
        String sql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "id INT PRIMARY KEY, "
                + "student_name VARCHAR(100) NOT NULL"
                + ") ENGINE=InnoDB";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static int[] insertBatchInTransaction(
            Connection connection, boolean simulateFailure) throws SQLException {

        boolean originalAutoCommit = connection.getAutoCommit();

        try {
            connection.setAutoCommit(false);

            String sql = "INSERT INTO " + TABLE_NAME
                    + " (id, student_name) VALUES (?, ?)";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                for (int id = 1; id <= 5; id++) {
                    statement.setInt(1, id);
                    statement.setString(2, "Student " + id);
                    statement.addBatch();
                }

                if (simulateFailure) {
                    // ID 1 already exists in this batch, causing a primary-key conflict.
                    statement.setInt(1, 1);
                    statement.setString(2, "Duplicate Student");
                    statement.addBatch();
                }

                int[] updateCounts = statement.executeBatch();
                connection.commit();
                return updateCounts;
            }

        } catch (SQLException | RuntimeException e) {
            try {
                connection.rollback();
                System.err.println("Transaction rolled back.");
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            throw e;

        } finally {
            try {
                connection.setAutoCommit(originalAutoCommit);
            } catch (SQLException resetError) {
                System.err.println("Could not restore auto-commit: "
                        + resetError.getMessage());
            }
        }
    }

    private static int countRows(Connection connection) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + TABLE_NAME;

        try (Statement statement = connection.createStatement();
             var resultSet = statement.executeQuery(sql)) {
            resultSet.next();
            return resultSet.getInt(1);
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Run with simulateFailure = false and verify that five rows are inserted.
 * 2. Clear the table:
 *      DELETE FROM batch_transaction_demo;
 * 3. Set simulateFailure = true and run again.
 * 4. Observe the batch exception and rollback behavior.
 *
 * Important:
 * - Batch update counts may include SUCCESS_NO_INFO or EXECUTE_FAILED.
 * - Drivers can differ in how they report batch failures.
 * - Transactions require a transactional storage engine such as InnoDB.
 * - A rollback undoes changes in the current transaction, not earlier commits.
 */
