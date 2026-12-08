import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public class JDBCOptimisticLockingDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Optimistic Locking Demo ===");

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            createTable(connection);
            resetDemoRecord(connection);

            System.out.println("\n--- Initial Record ---");
            displayRecord(connection);

            // Simulate two users reading the same record concurrently.
            int userOneVersion;
            int userTwoVersion;

            try (Connection userOne = DriverManager.getConnection(URL, USER, PASSWORD);
                 Connection userTwo = DriverManager.getConnection(URL, USER, PASSWORD)) {

                userOneVersion = readVersion(userOne);
                userTwoVersion = readVersion(userTwo);

                System.out.println("\nUser 1 reads version: " + userOneVersion);
                System.out.println("User 2 reads version: " + userTwoVersion);

                // User 1 updates first, matching the version it originally read.
                boolean userOneUpdated =
                        updateBalance(userOne, 1200.00, userOneVersion);

                System.out.println("\nUser 1 update successful: " + userOneUpdated);

                // User 2 tries to update using its now-stale version.
                boolean userTwoUpdated =
                        updateBalance(userTwo, 900.00, userTwoVersion);

                System.out.println("User 2 update successful: " + userTwoUpdated);

                if (!userTwoUpdated) {
                    System.out.println(
                            "Conflict detected: the record was changed by another user."
                    );
                }
            }

            System.out.println("\n--- Final Record ---");
            displayRecord(connection);

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nOptimistic locking demonstration completed.");
    }

    private static void createTable(Connection connection) throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS optimistic_accounts (
                    id INT PRIMARY KEY,
                    account_holder VARCHAR(100) NOT NULL,
                    balance DECIMAL(12, 2) NOT NULL,
                    version INT NOT NULL DEFAULT 0
                ) ENGINE=InnoDB
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void resetDemoRecord(Connection connection)
            throws SQLException {
        String sql = """
                INSERT INTO optimistic_accounts
                    (id, account_holder, balance, version)
                VALUES (1, 'Naveed', 1000.00, 0)
                ON DUPLICATE KEY UPDATE
                    account_holder = 'Naveed',
                    balance = 1000.00,
                    version = 0
                """;

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static int readVersion(Connection connection) throws SQLException {
        String sql = "SELECT version FROM optimistic_accounts WHERE id = ?";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, 1);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    return resultSet.getInt("version");
                }
                throw new SQLException("Account not found.");
            }
        }
    }

    // Update succeeds only if the stored version still matches the version read.
    private static boolean updateBalance(
            Connection connection, double newBalance, int expectedVersion)
            throws SQLException {

        String sql = """
                UPDATE optimistic_accounts
                SET balance = ?, version = version + 1
                WHERE id = ? AND version = ?
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setBigDecimal(1, java.math.BigDecimal.valueOf(newBalance));
            statement.setInt(2, 1);
            statement.setInt(3, expectedVersion);

            return statement.executeUpdate() == 1;
        }
    }

    private static void displayRecord(Connection connection)
            throws SQLException {
        String sql = """
                SELECT id, account_holder, balance, version
                FROM optimistic_accounts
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
                    System.out.println("Version: "
                            + resultSet.getInt("version"));
                }
            }
        }
    }
}
