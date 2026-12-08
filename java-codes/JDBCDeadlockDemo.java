import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class JDBCDeadlockDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    private static final CountDownLatch BOTH_TRANSACTIONS_LOCKED_FIRST_ROW =
            new CountDownLatch(2);

    public static void main(String[] args) {
        System.out.println("=== JDBC Deadlock Demo ===");

        try (Connection setupConnection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            createTable(setupConnection);
            resetAccounts(setupConnection);

            System.out.println("\nInitial account balances:");
            displayBalances(setupConnection);

            ExecutorService executor = Executors.newFixedThreadPool(2);

            try {
                // Transaction A locks account 1, then requests account 2.
                executor.submit(() -> runTransaction("Transaction A", 1, 2));

                // Transaction B locks account 2, then requests account 1.
                executor.submit(() -> runTransaction("Transaction B", 2, 1));

                executor.shutdown();

                if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                    System.out.println("Transactions did not finish in time.");
                }
            } catch (InterruptedException exception) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
                System.out.println("Main thread was interrupted.");
            }

            System.out.println("\nFinal account balances:");
            displayBalances(setupConnection);

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nDeadlock demonstration completed.");
    }

    private static void createTable(Connection connection)
            throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS deadlock_accounts (
                    id INT PRIMARY KEY,
                    account_holder VARCHAR(100) NOT NULL,
                    balance DECIMAL(12, 2) NOT NULL
                ) ENGINE=InnoDB
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void resetAccounts(Connection connection)
            throws SQLException {
        String sql = """
                INSERT INTO deadlock_accounts (id, account_holder, balance)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    account_holder = VALUES(account_holder),
                    balance = VALUES(balance)
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, 1);
            statement.setString(2, "Naveed");
            statement.setBigDecimal(3, new java.math.BigDecimal("1000.00"));
            statement.executeUpdate();

            statement.setInt(1, 2);
            statement.setString(2, "Aisha");
            statement.setBigDecimal(3, new java.math.BigDecimal("1000.00"));
            statement.executeUpdate();
        }
    }

    private static void runTransaction(
            String transactionName, int firstAccount, int secondAccount) {

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            connection.setAutoCommit(false);
            connection.setTransactionIsolation(
                    Connection.TRANSACTION_READ_COMMITTED);

            try {
                lockAccount(connection, firstAccount);
                System.out.println(transactionName
                        + " locked account " + firstAccount + ".");

                // Ensure both transactions hold their first lock before
                // either transaction attempts to acquire its second lock.
                BOTH_TRANSACTIONS_LOCKED_FIRST_ROW.countDown();

                if (!BOTH_TRANSACTIONS_LOCKED_FIRST_ROW.await(
                        10, TimeUnit.SECONDS)) {
                    throw new SQLException(
                            "Timed out waiting for the other transaction.");
                }

                System.out.println(transactionName
                        + " now requests account " + secondAccount + ".");

                lockAccount(connection, secondAccount);

                // Reaching this point means the transaction acquired both locks.
                connection.commit();
                System.out.println(transactionName + " committed successfully.");

            } catch (SQLException exception) {
                connection.rollback();

                if (exception.getErrorCode() == 1213
                        || "40001".equals(exception.getSQLState())) {
                    System.out.println(transactionName
                            + " was selected as the deadlock victim.");
                    System.out.println("MySQL rolled back this transaction: "
                            + exception.getMessage());
                } else {
                    System.out.println(transactionName
                            + " rolled back: " + exception.getMessage());
                }

            } catch (InterruptedException exception) {
                connection.rollback();
                Thread.currentThread().interrupt();
                System.out.println(transactionName + " was interrupted.");
            } finally {
                connection.setAutoCommit(true);
            }

        } catch (SQLException exception) {
            System.out.println(transactionName
                    + " connection error: " + exception.getMessage());
        }
    }

    private static void lockAccount(Connection connection, int accountId)
            throws SQLException {
        String sql = """
                SELECT balance
                FROM deadlock_accounts
                WHERE id = ?
                FOR UPDATE
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, accountId);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("Account not found: " + accountId);
                }
            }
        }
    }

    private static void displayBalances(Connection connection)
            throws SQLException {
        String sql = """
                SELECT id, account_holder, balance
                FROM deadlock_accounts
                ORDER BY id
                """;

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {

            while (resultSet.next()) {
                System.out.println(
                        "Account " + resultSet.getInt("id")
                                + " (" + resultSet.getString("account_holder")
                                + "): " + resultSet.getBigDecimal("balance")
                );
            }
        }
    }
}
