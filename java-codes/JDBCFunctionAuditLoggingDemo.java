/*
 * Program 166: JDBCFunctionAuditLoggingDemo
 *
 * PostgreSQL-specific demonstration of an audit record written by a
 * stored function in the same transaction as the business operation.
 *
 * Prerequisites:
 *   1. PostgreSQL database named college_db.
 *   2. PostgreSQL JDBC driver on the classpath:
 *      org.postgresql:postgresql
 *   3. Environment variables:
 *      DB_URL      (example: jdbc:postgresql://localhost:5432/college_db)
 *      DB_USER
 *      DB_PASSWORD
 *
 * Important: because the audit INSERT is transactional, it is rolled back
 * together with the account update. This example records committed actions;
 * it does not provide durable logging of failed or rolled-back attempts.
 */

import java.math.BigDecimal;
import java.sql.*;

public class JDBCFunctionAuditLoggingDemo {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");

    public static void main(String[] args) {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD environment variables.");
            return;
        }

        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createDemoObjects(connection);
            seedAccount(connection, 1, "Asha", new BigDecimal("1000.00"));

            System.out.println("Initial account:");
            showAccount(connection, 1);

            System.out.println("\nExecuting a successful transfer...");
            executeTransfer(connection, 1, new BigDecimal("125.00"),
                    "ATM withdrawal");

            System.out.println("\nAttempting an invalid transfer...");
            try {
                executeTransfer(connection, 1, new BigDecimal("5000.00"),
                        "Attempt exceeding balance");
            } catch (SQLException exception) {
                System.out.println("Operation rejected: " + exception.getMessage());
                System.out.println("SQLState: " + exception.getSQLState());
            }

            System.out.println("\nFinal account:");
            showAccount(connection, 1);

            System.out.println("\nCommitted audit records:");
            showAuditLog(connection, 1);

        } catch (SQLException exception) {
            System.err.println("Database error: " + exception.getMessage());
            System.err.println("SQLState: " + exception.getSQLState());
        }
    }

    private static void createDemoObjects(Connection connection)
            throws SQLException {
        String createAccounts = """
                CREATE TABLE IF NOT EXISTS jdbc_audit_demo_accounts (
                    account_id INTEGER PRIMARY KEY,
                    owner_name VARCHAR(100) NOT NULL,
                    balance NUMERIC(12, 2) NOT NULL CHECK (balance >= 0)
                )
                """;

        String createAudit = """
                CREATE TABLE IF NOT EXISTS jdbc_audit_demo_log (
                    audit_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    database_user TEXT NOT NULL,
                    session_user_name TEXT NOT NULL,
                    action_name TEXT NOT NULL,
                    account_id INTEGER NOT NULL,
                    amount NUMERIC(12, 2) NOT NULL,
                    details TEXT,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """;

        String createFunction = """
                CREATE OR REPLACE FUNCTION jdbc_audit_demo_withdraw(
                    p_account_id INTEGER,
                    p_amount NUMERIC,
                    p_details TEXT
                )
                RETURNS NUMERIC
                LANGUAGE plpgsql
                AS $$
                DECLARE
                    v_balance NUMERIC(12, 2);
                BEGIN
                    IF p_amount IS NULL OR p_amount <= 0 THEN
                        RAISE EXCEPTION 'Amount must be greater than zero'
                            USING ERRCODE = '22023';
                    END IF;

                    UPDATE jdbc_audit_demo_accounts
                    SET balance = balance - p_amount
                    WHERE account_id = p_account_id
                      AND balance >= p_amount
                    RETURNING balance INTO v_balance;

                    IF NOT FOUND THEN
                        RAISE EXCEPTION 'Account not found or insufficient funds'
                            USING ERRCODE = 'P0001';
                    END IF;

                    INSERT INTO jdbc_audit_demo_log (
                        database_user, session_user_name, action_name,
                        account_id, amount, details
                    )
                    VALUES (
                        CURRENT_USER, SESSION_USER, 'WITHDRAW',
                        p_account_id, p_amount, p_details
                    );

                    RETURN v_balance;
                END;
                $$
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(createAccounts);
            statement.execute(createAudit);
            statement.execute(createFunction);
        }
    }

    private static void seedAccount(Connection connection, int accountId,
                                    String owner, BigDecimal openingBalance)
            throws SQLException {
        String sql = """
                INSERT INTO jdbc_audit_demo_accounts
                    (account_id, owner_name, balance)
                VALUES (?, ?, ?)
                ON CONFLICT (account_id) DO NOTHING
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, accountId);
            statement.setString(2, owner);
            statement.setBigDecimal(3, openingBalance);
            statement.executeUpdate();
        }
    }

    private static void executeTransfer(Connection connection, int accountId,
                                        BigDecimal amount, String details)
            throws SQLException {
        boolean previousAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);

        try {
            String sql = "SELECT jdbc_audit_demo_withdraw(?, ?, ?)";

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, accountId);
                statement.setBigDecimal(2, amount);
                statement.setString(3, details);

                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next()) {
                        System.out.println("New balance: "
                                + resultSet.getBigDecimal(1));
                    }
                }
            }

            connection.commit();
            System.out.println("Transaction committed; audit row persisted.");

        } catch (SQLException exception) {
            try {
                connection.rollback();
                System.out.println("Transaction rolled back; no audit row persisted for this attempt.");
            } catch (SQLException rollbackException) {
                exception.addSuppressed(rollbackException);
            }
            throw exception;

        } finally {
            connection.setAutoCommit(previousAutoCommit);
        }
    }

    private static void showAccount(Connection connection, int accountId)
            throws SQLException {
        String sql = """
                SELECT account_id, owner_name, balance
                FROM jdbc_audit_demo_accounts
                WHERE account_id = ?
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, accountId);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.printf("Account %d | %s | Balance: %s%n",
                            resultSet.getInt("account_id"),
                            resultSet.getString("owner_name"),
                            resultSet.getBigDecimal("balance"));
                } else {
                    System.out.println("Account not found.");
                }
            }
        }
    }

    private static void showAuditLog(Connection connection, int accountId)
            throws SQLException {
        String sql = """
                SELECT audit_id, database_user, session_user_name,
                       action_name, amount, details, created_at
                FROM jdbc_audit_demo_log
                WHERE account_id = ?
                ORDER BY audit_id
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, accountId);

            try (ResultSet resultSet = statement.executeQuery()) {
                boolean found = false;

                while (resultSet.next()) {
                    found = true;
                    System.out.printf(
                            "#%d | DB user: %s | Session user: %s | %s | Amount: %s | %s | %s%n",
                            resultSet.getLong("audit_id"),
                            resultSet.getString("database_user"),
                            resultSet.getString("session_user_name"),
                            resultSet.getString("action_name"),
                            resultSet.getBigDecimal("amount"),
                            resultSet.getString("details"),
                            resultSet.getTimestamp("created_at"));
                }

                if (!found) {
                    System.out.println("No audit records found.");
                }
            }
        }
    }
}
