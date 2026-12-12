import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates JDBC batch processing that invokes a PostgreSQL stored function.
 *
 * Each batch entry inserts an adjustment record. The INSERT calls a stored
 * function that locks a product row, changes its stock quantity, and returns
 * the new quantity. The whole batch runs in one JDBC transaction.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 */
public class JDBCFunctionBatchProcessingDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String PRODUCT_TABLE = "jdbc_function_batch_products";
    private static final String LOG_TABLE = "jdbc_function_batch_log";
    private static final String FUNCTION_NAME = "jdbc_demo_adjust_stock";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createTables(connection);
            createFunction(connection);

            System.out.println("Initial product stock:");
            displayProducts(connection);

            processAdjustmentsAsBatch(connection);

            System.out.println("\nStock after batch processing:");
            displayProducts(connection);

            System.out.println("\nAdjustment log:");
            displayAdjustmentLog(connection);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createTables(Connection connection) throws SQLException {
        String productsSql = "CREATE TABLE IF NOT EXISTS " + PRODUCT_TABLE + " ("
                + "product_id INTEGER PRIMARY KEY, "
                + "product_name VARCHAR(100) NOT NULL, "
                + "stock_quantity INTEGER NOT NULL CHECK (stock_quantity >= 0)"
                + ")";

        String logSql = "CREATE TABLE IF NOT EXISTS " + LOG_TABLE + " ("
                + "log_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, "
                + "product_id INTEGER NOT NULL REFERENCES " + PRODUCT_TABLE
                + "(product_id), "
                + "quantity_change INTEGER NOT NULL, "
                + "remaining_quantity INTEGER NOT NULL, "
                + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP"
                + ")";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(productsSql);
            statement.executeUpdate(logSql);
            statement.executeUpdate("DELETE FROM " + LOG_TABLE);
            statement.executeUpdate("DELETE FROM " + PRODUCT_TABLE);
            statement.executeUpdate("INSERT INTO " + PRODUCT_TABLE
                    + " (product_id, product_name, stock_quantity) VALUES "
                    + "(1, 'Laptop', 20), (2, 'Keyboard', 50), (3, 'Mouse', 75)");
        }
    }

    private static void createFunction(Connection connection) throws SQLException {
        String sql = "CREATE OR REPLACE FUNCTION " + FUNCTION_NAME
                + "(p_product_id INTEGER, p_change INTEGER) "
                + "RETURNS INTEGER LANGUAGE plpgsql AS $$ "
                + "DECLARE current_stock INTEGER; "
                + "DECLARE updated_stock INTEGER; "
                + "BEGIN "
                + "IF p_change IS NULL OR p_change = 0 THEN "
                + "RAISE EXCEPTION USING ERRCODE = 'P3001', "
                + "MESSAGE = 'Stock change must not be zero'; "
                + "END IF; "
                + "SELECT stock_quantity INTO current_stock FROM " + PRODUCT_TABLE
                + " WHERE product_id = p_product_id FOR UPDATE; "
                + "IF NOT FOUND THEN "
                + "RAISE EXCEPTION USING ERRCODE = 'P3002', "
                + "MESSAGE = 'Product does not exist'; "
                + "END IF; "
                + "updated_stock := current_stock + p_change; "
                + "IF updated_stock < 0 THEN "
                + "RAISE EXCEPTION USING ERRCODE = 'P3003', "
                + "MESSAGE = 'Insufficient stock'; "
                + "END IF; "
                + "UPDATE " + PRODUCT_TABLE
                + " SET stock_quantity = updated_stock WHERE product_id = p_product_id; "
                + "RETURN updated_stock; "
                + "END; $$";

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
        System.out.println("Stock adjustment function is ready.");
    }

    private static void processAdjustmentsAsBatch(Connection connection)
            throws SQLException {
        boolean originalAutoCommit = connection.getAutoCommit();
        String sql = "INSERT INTO " + LOG_TABLE
                + " (product_id, quantity_change, remaining_quantity) "
                + "VALUES (?, ?, " + FUNCTION_NAME + "(?, ?))";

        try {
            connection.setAutoCommit(false);

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                addAdjustment(statement, 1, -2);
                addAdjustment(statement, 2, -5);
                addAdjustment(statement, 3, 10);

                int[] counts = statement.executeBatch();
                int successfulEntries = 0;

                for (int count : counts) {
                    if (count == Statement.EXECUTE_FAILED) {
                        throw new SQLException("A batch adjustment failed.");
                    }
                    if (count == 1 || count == Statement.SUCCESS_NO_INFO) {
                        successfulEntries++;
                    }
                }

                connection.commit();
                System.out.println("Batch committed. Successful entries: "
                        + successfulEntries);
            }

        } catch (SQLException | RuntimeException e) {
            try {
                connection.rollback();
                System.err.println("Batch failed; all changes were rolled back.");
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            throw e;

        } finally {
            connection.setAutoCommit(originalAutoCommit);
        }
    }

    private static void addAdjustment(
            PreparedStatement statement, int productId, int change)
            throws SQLException {
        statement.setInt(1, productId);
        statement.setInt(2, change);
        statement.setInt(3, productId);
        statement.setInt(4, change);
        statement.addBatch();
    }

    private static void displayProducts(Connection connection) throws SQLException {
        String sql = "SELECT product_id, product_name, stock_quantity FROM "
                + PRODUCT_TABLE + " ORDER BY product_id";

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                System.out.printf("Product %d | %-10s | Stock: %d%n",
                        resultSet.getInt("product_id"),
                        resultSet.getString("product_name"),
                        resultSet.getInt("stock_quantity"));
            }
        }
    }

    private static void displayAdjustmentLog(Connection connection)
            throws SQLException {
        String sql = "SELECT product_id, quantity_change, remaining_quantity, "
                + "created_at FROM " + LOG_TABLE + " ORDER BY log_id";

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                System.out.printf("Product %d | Change: %+d | Remaining: %d | %s%n",
                        resultSet.getInt("product_id"),
                        resultSet.getInt("quantity_change"),
                        resultSet.getInt("remaining_quantity"),
                        resultSet.getTimestamp("created_at"));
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
 * 1. Add more products and adjustment entries.
 * 2. Change one adjustment to remove more stock than is available. The
 *    function should raise an exception and the batch transaction should roll back.
 * 3. Inspect the adjustment log to verify that successful batches are recorded.
 *
 * Notes:
 * - PreparedStatement.addBatch() queues parameter sets for execution.
 * - The stored function runs as part of each INSERT statement in the batch.
 * - The Java transaction commits all stock changes and log entries together.
 * - PostgreSQL functions cannot commit independently of the caller's transaction.
 * - Batch update counts may include SUCCESS_NO_INFO or EXECUTE_FAILED.
 * - This is a teaching example; production inventory systems need additional
 *   authorization, auditing, idempotency, and concurrency design.
 */
