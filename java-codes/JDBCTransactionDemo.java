import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public class JDBCTransactionDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Transaction Demo ===");

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            createAccountsTable(connection);
            seedDemoAccounts(connection);

            System.out.println("\n--- Balances Before Transfer ---");
            displayBalances(connection);

            // Transfer 100.00 from account 1 to account 2.
            transferMoney(connection, 1, 2, new BigDecimal("100.00"));

            System.out.println("\n--- Balances After Transfer ---");
            displayBalances(connection);

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
        }

        System.out.println("\nTransaction demonstration completed.");
    }

    private static void createAccountsTable(Connection connection)
            throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS bank_accounts (
                    account_id INT PRIMARY KEY,
                    account_holder VARCHAR(100) NOT NULL,
                    balance DECIMAL(12, 2) NOT NULL
                )
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeUpdate();
        }
    }

    // Insert predictable demo accounts only if they do not already exist.
    private static void seedDemoAccounts(Connection connection)
            throws SQLException {
        String sql = """
                INSERT INTO bank_accounts (account_id, account_holder, balance)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE account_id = account_id
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, 1);
            statement.setString(2, "Naveed");
            statement.setBigDecimal(3, new BigDecimal("1000.00"));
            statement.executeUpdate();

            statement.setInt(1, 2);
            statement.setString(2, "Aisha");
            statement.setBigDecimal(3, new BigDecimal("500.00"));
            statement.executeUpdate();
        }
    }

    private static void transferMoney(
            Connection connection,
            int fromAccount,
            int toAccount,
            BigDecimal amount) throws SQLException {

        if (fromAccount == toAccount) {
            throw new IllegalArgumentException(
                    "Source and destination accounts must be different.");
        }

        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException(
                    "Transfer amount must be greater than zero.");
        }

        boolean originalAutoCommit = connection.getAutoCommit();

        try {
            // Begin a transaction: changes are not committed automatically.
            connection.setAutoCommit(false);

            BigDecimal sourceBalance = getBalanceForUpdate(
                    connection, fromAccount);

            // Lock the destination row too, ensuring both accounts exist
            // and preventing concurrent updates while the transfer runs.
            getBalanceForUpdate(connection, toAccount);

            if (sourceBalance.compareTo(amount) < 0) {
                throw new SQLException("Insufficient funds.");
            }

            String debitSQL =
                    "UPDATE bank_accounts SET balance = balance - ? WHERE account_id = ?";
            try (PreparedStatement debit =
                         connection.prepareStatement(debitSQL)) {
                debit.setBigDecimal(1, amount);
                debit.setInt(2, fromAccount);

                if (debit.executeUpdate() != 1) {
                    throw new SQLException("Could not debit source account.");
                }
            }

            String creditSQL =
                    "UPDATE bank_accounts SET balance = balance + ? WHERE account_id = ?";
            try (PreparedStatement credit =
                         connection.prepareStatement(creditSQL)) {
                credit.setBigDecimal(1, amount);
                credit.setInt(2, toAccount);

                if (credit.executeUpdate() != 1) {
                    throw new SQLException("Could not credit destination account.");
                }
            }

            // Commit both updates together.
            connection.commit();
            System.out.println("\nTransfer successful: " + amount
                    + " transferred from account " + fromAccount
                    + " to account " + toAccount + ".");

        } catch (SQLException | RuntimeException exception) {
            // Undo all changes made in this transaction.
            try {
                connection.rollback();
                System.out.println("\nTransaction rolled back: "
                        + exception.getMessage());
            } catch (SQLException rollbackException) {
                exception.addSuppressed(rollbackException);
            }
            throw exception;
        } finally {
            // Restore the connection's original auto-commit setting.
            connection.setAutoCommit(originalAutoCommit);
        }
    }

    private static BigDecimal getBalanceForUpdate(
            Connection connection, int accountId) throws SQLException {
        String sql =
                "SELECT balance FROM bank_accounts WHERE account_id = ? FOR UPDATE";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, accountId);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException(
                            "Account not found: " + accountId);
                }
                return resultSet.getBigDecimal("balance");
            }
        }
    }

    private static void displayBalances(Connection connection)
            throws SQLException {
        String sql = """
                SELECT account_id, account_holder, balance
                FROM bank_accounts
                ORDER BY account_id
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {

            while (resultSet.next()) {
                System.out.println(
                        "Account: " + resultSet.getInt("account_id")
                                + ", Holder: " + resultSet.getString("account_holder")
                                + ", Balance: " + resultSet.getBigDecimal("balance")
                );
            }
        }
    }
}
