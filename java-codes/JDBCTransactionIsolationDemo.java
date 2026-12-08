import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public class JDBCTransactionIsolationDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Transaction Isolation Demo ===");

        try (Connection setupConnection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            createDemoTable(setupConnection);
            resetDemoData(setupConnection);

            // Display the isolation levels supported by the JDBC driver.
            System.out.println("\n--- Supported Isolation Levels ---");
            int supported = setupConnection.getMetaData()
                    .getDatabaseMajorVersion();
            System.out.println("MySQL major version: " + supported);

            showIsolationLevel("READ_UNCOMMITTED",
                    Connection.TRANSACTION_READ_UNCOMMITTED);
            showIsolationLevel("READ_COMMITTED",
                    Connection.TRANSACTION_READ_COMMITTED);
            showIsolationLevel("REPEATABLE_READ",
                    Connection.TRANSACTION_REPEATABLE_READ);
            showIsolationLevel("SERIALIZABLE",
                    Connection.TRANSACTION_SERIALIZABLE);

            // Demonstrate setting and reading the connection's isolation level.
            System.out.println("\n--- Configure Isolation Level ---");
            int originalLevel = setupConnection.getTransactionIsolation();

            setupConnection.setTransactionIsolation(
                    Connection.TRANSACTION_READ_COMMITTED);
            System.out.println("Configured level: "
                    + isolationName(setupConnection.getTransactionIsolation()));

            setupConnection.setTransactionIsolation(originalLevel);
            System.out.println("Restored level: "
                    + isolationName(setupConnection.getTransactionIsolation()));

            // Each demonstration uses two separate connections to the database.
            demonstrateRepeatableRead();
            demonstrateReadCommitted();

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nTransaction isolation demonstration completed.");
    }

    private static void createDemoTable(Connection connection)
            throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS isolation_demo (
                    id INT PRIMARY KEY,
                    balance DECIMAL(12, 2) NOT NULL
                ) ENGINE=InnoDB
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void resetDemoData(Connection connection)
            throws SQLException {
        String sql = """
                INSERT INTO isolation_demo (id, balance)
                VALUES (1, 1000.00)
                ON DUPLICATE KEY UPDATE balance = 1000.00
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void showIsolationLevel(String name, int level) {
        System.out.println(name + " = " + level);
    }

    private static String isolationName(int level) {
        return switch (level) {
            case Connection.TRANSACTION_READ_UNCOMMITTED -> "READ_UNCOMMITTED";
            case Connection.TRANSACTION_READ_COMMITTED -> "READ_COMMITTED";
            case Connection.TRANSACTION_REPEATABLE_READ -> "REPEATABLE_READ";
            case Connection.TRANSACTION_SERIALIZABLE -> "SERIALIZABLE";
            default -> "UNKNOWN";
        };
    }

    /*
     * Repeatable read: the first transaction reads a row, another connection
     * updates and commits it, and the first transaction reads it again.
     * In InnoDB, consistent reads in this transaction see the same snapshot.
     */
    private static void demonstrateRepeatableRead() throws SQLException {
        System.out.println("\n--- REPEATABLE_READ Demonstration ---");

        try (Connection reader = DriverManager.getConnection(URL, USER, PASSWORD);
             Connection writer = DriverManager.getConnection(URL, USER, PASSWORD)) {

            reader.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            reader.setAutoCommit(false);

            writer.setAutoCommit(false);

            try {
                System.out.println("Reader first balance: " + readBalance(reader));

                try (PreparedStatement update = writer.prepareStatement(
                        "UPDATE isolation_demo SET balance = 1200.00 WHERE id = 1")) {
                    update.executeUpdate();
                }
                writer.commit();

                System.out.println("Writer committed an updated balance.");
                System.out.println("Reader second balance: " + readBalance(reader));

                reader.commit();
            } catch (SQLException exception) {
                reader.rollback();
                writer.rollback();
                throw exception;
            } finally {
                if (!writer.getAutoCommit()) {
                    writer.rollback();
                    writer.setAutoCommit(true);
                }
                if (!reader.getAutoCommit()) {
                    reader.rollback();
                    reader.setAutoCommit(true);
                }
            }
        }
    }

    /*
     * Read committed: each consistent read sees data committed before that
     * read begins. The second read can therefore see the writer's update.
     */
    private static void demonstrateReadCommitted() throws SQLException {
        System.out.println("\n--- READ_COMMITTED Demonstration ---");

        try (Connection reader = DriverManager.getConnection(URL, USER, PASSWORD);
             Connection writer = DriverManager.getConnection(URL, USER, PASSWORD)) {

            reader.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            reader.setAutoCommit(false);

            writer.setAutoCommit(false);

            try {
                System.out.println("Reader first balance: " + readBalance(reader));

                try (PreparedStatement update = writer.prepareStatement(
                        "UPDATE isolation_demo SET balance = 1500.00 WHERE id = 1")) {
                    update.executeUpdate();
                }
                writer.commit();

                System.out.println("Writer committed an updated balance.");
                System.out.println("Reader second balance: " + readBalance(reader));

                reader.commit();
            } catch (SQLException exception) {
                reader.rollback();
                writer.rollback();
                throw exception;
            } finally {
                if (!writer.getAutoCommit()) {
                    writer.rollback();
                    writer.setAutoCommit(true);
                }
                if (!reader.getAutoCommit()) {
                    reader.rollback();
                    reader.setAutoCommit(true);
                }
            }
        }
    }

    private static String readBalance(Connection connection)
            throws SQLException {
        String sql = "SELECT balance FROM isolation_demo WHERE id = 1";

        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            if (resultSet.next()) {
                return resultSet.getBigDecimal("balance").toPlainString();
            }
            throw new SQLException("Demo account was not found.");
        }
    }
}
