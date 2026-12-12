import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates how a PostgreSQL stored function participates in a JDBC
 * transaction controlled by the Java application.
 *
 * The function transfers funds between two accounts. Java disables
 * auto-commit, calls the function, then commits on success or rolls back
 * when the function raises an exception.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 */
public class JDBCFunctionTransactionDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String ACCOUNT_TABLE = "jdbc_function_tx_accounts";
    private static final String FUNCTION_NAME = "jdbc_demo_transfer_funds";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedAccounts(connection);
            createTransferFunction(connection);

            System.out.println("Initial account balances:");
            displayBalances(connection);

            System.out.println("\n=== Successful transfer ===");
            executeTransferTransaction(
                    connection, 1, 2, new BigDecimal("100.00"));
            displayBalances(connection);

            System.out.println("\n=== Transfer that should fail and roll back ===");
            executeTransferTransaction(
                    connection, 1, 2, new BigDecimal("1000.00"));
            displayBalances(connection);

        } catch (SQLException e) {
            System.err.println("Database setup or connection failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
        }
    }

    private static void createAndSeedAccounts(Connection connection)
            throws SQLException {
        String createSql = "CREATE TABLE IF NOT EXISTS " + ACCOUNT_TABLE + " ("
                + "account_id INTEGER PRIMARY KEY, "
                + "owner_name VARCHAR(100) NOT NULL, "
                + "balance NUMERIC(12, 2) NOT NULL CHECK (balance >= 0)"
                + ")";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(createSql);
            statement.executeUpdate("DELETE FROM " + ACCOUNT_TABLE);
            statement.executeUpdate("INSERT INTO " + ACCOUNT_TABLE
                    + " (account_id, owner_name, balance) VALUES "
                    + "(1, 'Aarav', 500.00), (2, 'Diya', 250.00)");
        }
    }

    private static void createTransferFunction(Connection connection)
            throws SQLException {
        String sql = "CREATE OR REPLACE FUNCTION " + FUNCTION_NAME
                + "(p_from INTEGER, p_to INTEGER, p_amount NUMERIC) "
                + "RETURNS TEXT LANGUAGE plpgsql AS $$ "
                + "DECLARE source_balance NUMERIC(12, 2); "
                + "BEGIN "
                + "IF p_amount IS NULL OR p_amount <= 0 THEN "
                + "RAISE EXCEPTION USING ERRCODE = 'P2001', "
                + "MESSAGE = 'Transfer amount must be greater than zero'; "
                + "END IF; "
                + "IF p_from = p_to THEN "
                + "RAISE EXCEPTION USING ERRCODE = 'P2002', "
                + "MESSAGE = 'Source and destination accounts must differ'; "
                + "END IF; "
                + "PERFORM 1 FROM " + ACCOUNT_TABLE
                + " WHERE account_id IN (p_from, p_to) "
                + "ORDER BY account_id FOR UPDATE; "
                + "IF NOT EXISTS (SELECT 1 FROM " + ACCOUNT_TABLE
                + " WHERE account_id = p_from) OR NOT EXISTS (SELECT 1 FROM "
                + ACCOUNT_TABLE + " WHERE account_id = p_to) THEN "
                + "RAISE EXCEPTION USING ERRCODE = 'P2003', "
                + "MESSAGE = 'Source or destination account does not exist'; "
                + "END IF; "
                + "SELECT balance INTO source_balance FROM " + ACCOUNT_TABLE
                + " WHERE account_id = p_from; "
                + "IF source_balance < p_amount THEN "
                + "RAISE EXCEPTION USING ERRCODE = 'P2004', "
                + "MESSAGE = 'Insufficient funds'; "
                + "END IF; "
                + "UPDATE " + ACCOUNT_TABLE
                + " SET balance = balance - p_amount WHERE account_id = p_from; "
                + "UPDATE " + ACCOUNT_TABLE
                + " SET balance = balance + p_amount WHERE account_id = p_to; "
                + "RETURN 'Transfer completed'; "
                + "END; $$";

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void executeTransferTransaction(
            Connection connection, int fromId, int toId, BigDecimal amount) {
        boolean originalAutoCommit = true;

        try {
            originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);

            String sql = "SELECT " + FUNCTION_NAME + "(?, ?, ?)";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, fromId);
                statement.setInt(2, toId);
                statement.setBigDecimal(3, amount);

                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next()) {
                        System.out.println("Function response: "
                                + resultSet.getString(1));
                    }
                }
            }

            connection.commit();
            System.out.println("JDBC transaction committed.");

        } catch (SQLException e) {
            try {
                connection.rollback();
                System.out.println("JDBC transaction rolled back.");
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
                System.err.println("Rollback failed: " + rollbackError.getMessage());
            }

            System.out.println("Transfer failed: " + e.getMessage());
            System.out.println("SQLState: " + e.getSQLState());

        } finally {
            try {
                connection.setAutoCommit(originalAutoCommit);
            } catch (SQLException e) {
                System.err.println("Could not restore auto-commit: " + e.getMessage());
            }
        }
    }

    private static void displayBalances(Connection connection) throws SQLException {
        String sql = "SELECT account_id, owner_name, balance FROM "
                + ACCOUNT_TABLE + " ORDER BY account_id";

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                System.out.printf("Account %d | %-10s | Balance: %s%n",
                        resultSet.getInt("account_id"),
                        resultSet.getString("owner_name"),
                        resultSet.getBigDecimal("balance"));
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
 * 1. Try transferring an amount of zero or a negative amount.
 * 2. Try using the same account as both source and destination.
 * 3. Try a non-existent account ID.
 * 4. Inspect the balances after a failed transfer to confirm that no partial
 *    debit or credit was committed.
 *
 * Notes:
 * - A stored function executes inside the caller's current transaction.
 * - PostgreSQL functions cannot independently COMMIT or ROLLBACK; the caller
 *   controls the transaction boundary.
 * - The Java code commits only after the function call succeeds.
 * - On SQLException, Java rolls back the transaction.
 * - SELECT ... FOR UPDATE locks the selected account rows while the transfer
 *   transaction is active. Keep transactions short to reduce lock contention.
 * - This is a teaching example, not a complete production banking system.
 */
