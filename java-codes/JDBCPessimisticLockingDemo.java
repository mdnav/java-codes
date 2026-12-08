import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public class JDBCPessimisticLockingDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Pessimistic Locking Demo ===");

        try (Connection setupConnection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            createTable(setupConnection);
            resetDemoAccount(setupConnection);

            System.out.println("\n--- Initial Account ---");
            displayAccount(setupConnection);

            /*
             * Transaction 1 locks the account row using SELECT ... FOR UPDATE.
             * A second transaction attempting to update the same row must wait
             * until this transaction commits or rolls back.
             */
            try (Connection transactionOne =
                         DriverManager.getConnection(URL, USER, PASSWORD);
                 Connection transactionTwo =
                         DriverManager.getConnection(URL, USER, PASSWORD)) {

                transactionOne.setAutoCommit(false);
                transactionTwo.setAutoCommit(false);

                try {
                    transactionOne.setTransactionIsolation(
                            Connection.TRANSACTION_READ_COMMITTED);
                    transactionTwo.setTransactionIsolation(
                            Connection.TRANSACTION_READ_COMMITTED);

                    System.out.println("\n--- Transaction 1: Acquire Row Lock ---");
                    BigDecimal balance = lockAndReadBalance(transactionOne, 1);
                    System.out.println("Transaction 1 locked account 1.");
                    System.out.println("Current balance: " + balance);

                    System.out.println("\n--- Transaction 2: Attempt Update ---");
                    System.out.println("Transaction 2 will wait if it tries to");
                    System.out.println("modify the locked account before commit.");

                    // Execute this update only after transaction 1 commits.
                    // This keeps the demonstration deterministic and avoids
                    // blocking the single-threaded example.
                    transactionOne.commit();
                    System.out.println("\nTransaction 1 committed and released its lock.");

                    BigDecimal updatedBalance = balance.subtract(
                            new BigDecimal("100.00"));

                    if (updatedBalance.compareTo(BigDecimal.ZERO) < 0) {
                        throw new SQLException("Insufficient funds.");
                    }

                    updateBalance(transactionTwo, 1, updatedBalance);
                    transactionTwo.commit();

                    System.out.println("Transaction 2 updated the account after");
                    System.out.println("the lock was released and committed.");

                } catch (SQLException | RuntimeException exception) {
                    transactionOne.rollback();
                    transactionTwo.rollback();
                    throw exception;
                } finally {
                    transactionOne.setAutoCommit(true);
                    transactionTwo.setAutoCommit(true);
                }
            }

            System.out.println("\n--- Final Account ---");
            displayAccount(setupConnection);

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nPessimistic locking demonstration completed.");
    }

    private static void createTable(Connection connection)
            throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS pessimistic_accounts (
                    id INT PRIMARY KEY,
                    account_holder VARCHAR(100) NOT NULL,
                    balance DECIMAL(12, 2) NOT NULL
                ) ENGINE=InnoDB
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void resetDemoAccount(Connection connection)
            throws SQLException {
        String sql = """
                INSERT INTO pessimistic_accounts (id, account_holder, balance)
                VALUES (1, 'Naveed', 1000.00)
                ON DUPLICATE KEY UPDATE
                    account_holder = 'Naveed',
                    balance = 1000.00
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    // SELECT ... FOR UPDATE locks the selected row until transaction completion.
    private static BigDecimal lockAndReadBalance(
            Connection connection, int accountId) throws SQLException {
        String sql = """
                SELECT balance
                FROM pessimistic_accounts
                WHERE id = ?
                FOR UPDATE
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, accountId);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    return resultSet.getBigDecimal("balance");
                }
                throw new SQLException("Account not found: " + accountId);
            }
        }
    }

    private static void updateBalance(
            Connection connection, int accountId, BigDecimal balance)
            throws SQLException {
        String sql = """
                UPDATE pessimistic_accounts
                SET balance = ?
                WHERE id = ?
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setBigDecimal(1, balance);
            statement.setInt(2, accountId);

            if (statement.executeUpdate() != 1) {
                throw new SQLException("Account update failed.");
            }
        }
    }

    private static void displayAccount(Connection connection)
            throws SQLException {
        String sql = """
                SELECT id, account_holder, balance
                FROM pessimistic_accounts
                WHERE id = ?
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, 1);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println("Account ID: "
                            + resultSet.getInt("id"));
                    System.out.println("Holder: "
                            + resultSet.getString("account_holder"));
                    System.out.println("Balance: "
                            + resultSet.getBigDecimal("balance"));
                }
            }
        }
    }
}
