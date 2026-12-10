import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Compares inserting rows one at a time with JDBC batch processing.
 *
 * This is an illustrative timing exercise, not a formal benchmark.
 * Results depend on the JDBC driver, database, network, indexes, and machine.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * The demo creates its own table and clears it before each test.
 */
public class JDBCBatchUpdatePerformanceDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final int ROW_COUNT = 2_000;
    private static final String TABLE_NAME = "batch_performance_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createTable(connection);

            long individualTime = runIndividualInserts(connection);
            long batchTime = runBatchInserts(connection);

            System.out.printf("%nIndividual inserts: %.2f ms%n",
                    individualTime / 1_000_000.0);
            System.out.printf("Batch inserts: %.2f ms%n",
                    batchTime / 1_000_000.0);

            if (batchTime > 0) {
                System.out.printf("Individual / batch time ratio: %.2fx%n",
                        (double) individualTime / batchTime);
            }

            System.out.println("Rows inserted in each test: " + ROW_COUNT);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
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

    private static long runIndividualInserts(Connection connection)
            throws SQLException {
        clearTable(connection);

        String sql = "INSERT INTO " + TABLE_NAME + " (id, student_name) VALUES (?, ?)";
        long start = System.nanoTime();

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 1; i <= ROW_COUNT; i++) {
                statement.setInt(1, i);
                statement.setString(2, "Student " + i);
                statement.executeUpdate();
            }
        }

        return System.nanoTime() - start;
    }

    private static long runBatchInserts(Connection connection)
            throws SQLException {
        clearTable(connection);

        String sql = "INSERT INTO " + TABLE_NAME + " (id, student_name) VALUES (?, ?)";
        long start = System.nanoTime();

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 1; i <= ROW_COUNT; i++) {
                statement.setInt(1, i);
                statement.setString(2, "Student " + i);
                statement.addBatch();
            }

            int[] updateCounts = statement.executeBatch();
            System.out.println("Batch result entries: " + updateCounts.length);
        }

        return System.nanoTime() - start;
    }

    private static void clearTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM " + TABLE_NAME);
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Experiments:
 * 1. Change ROW_COUNT to 100, 1_000, and 10_000.
 * 2. Compare timings across multiple runs.
 * 3. Try enabling driver batch rewriting where supported, for example:
 *    rewriteBatchedStatements=true in the MySQL JDBC URL.
 *
 * Notes:
 * - Both methods use the same PreparedStatement SQL and connection.
 * - This demo measures statement execution and does not wrap the inserts
 *   in one explicit transaction; auto-commit behavior can affect timings.
 * - For a fairer controlled comparison, use the same transaction strategy
 *   for both approaches and a benchmark harness such as JMH.
 * - Batch update counts may contain SUCCESS_NO_INFO or EXECUTE_FAILED
 *   constants rather than an exact affected-row count.
 */
