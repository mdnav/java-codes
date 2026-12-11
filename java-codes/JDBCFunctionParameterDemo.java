import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;

/**
 * Demonstrates PostgreSQL function parameters:
 * - IN parameters
 * - default parameter values
 * - parameterized function calls
 * - input validation inside a function
 * - handling SQL NULL and invalid input
 *
 * PostgreSQL functions use IN parameters by default. The example uses
 * PreparedStatement placeholders so input values are safely bound.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 */
public class JDBCFunctionParameterDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createFunctions(connection);

            callDiscountFunction(connection, new BigDecimal("1000.00"),
                    new BigDecimal("10.00"));
            callDefaultRateFunction(connection, new BigDecimal("250.00"));
            callDefaultRateFunction(connection, new BigDecimal("250.00"),
                    new BigDecimal("5.00"));
            callValidatedFunction(connection, 25);
            callValidatedFunction(connection, -4);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createFunctions(Connection connection) throws SQLException {
        String[] sqlStatements = {
                "CREATE OR REPLACE FUNCTION jdbc_demo_discount("
                        + "p_amount NUMERIC, p_percent NUMERIC) "
                        + "RETURNS NUMERIC LANGUAGE plpgsql AS $$ "
                        + "BEGIN "
                        + "IF p_amount IS NULL OR p_percent IS NULL THEN "
                        + "RAISE EXCEPTION 'Amount and percent cannot be NULL'; "
                        + "END IF; "
                        + "IF p_amount < 0 OR p_percent < 0 OR p_percent > 100 THEN "
                        + "RAISE EXCEPTION 'Amount must be non-negative and percent 0..100'; "
                        + "END IF; "
                        + "RETURN p_amount - (p_amount * p_percent / 100); "
                        + "END; $$",

                "CREATE OR REPLACE FUNCTION jdbc_demo_apply_rate("
                        + "p_amount NUMERIC, p_rate NUMERIC DEFAULT 10) "
                        + "RETURNS NUMERIC LANGUAGE SQL AS $$ "
                        + "SELECT p_amount + (p_amount * p_rate / 100) $$",

                "CREATE OR REPLACE FUNCTION jdbc_demo_validate_quantity("
                        + "p_quantity INTEGER) "
                        + "RETURNS TEXT LANGUAGE plpgsql AS $$ "
                        + "BEGIN "
                        + "IF p_quantity IS NULL OR p_quantity < 0 THEN "
                        + "RAISE EXCEPTION 'Quantity must be zero or greater'; "
                        + "END IF; "
                        + "RETURN 'Accepted quantity: ' || p_quantity; "
                        + "END; $$"
        };

        try (Statement statement = connection.createStatement()) {
            for (String sql : sqlStatements) {
                statement.execute(sql);
            }
        }
        System.out.println("Parameterized functions are ready.\n");
    }

    private static void callDiscountFunction(
            Connection connection, BigDecimal amount, BigDecimal percent)
            throws SQLException {

        String sql = "SELECT jdbc_demo_discount(?, ?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setBigDecimal(1, amount);
            statement.setBigDecimal(2, percent);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println("Discounted amount: "
                            + resultSet.getBigDecimal(1));
                }
            }
        } catch (SQLException e) {
            System.out.println("Discount function rejected the input: "
                    + e.getMessage());
        }
    }

    private static void callDefaultRateFunction(
            Connection connection, BigDecimal amount) throws SQLException {
        // Omitting the second argument uses the function's DEFAULT value.
        String sql = "SELECT jdbc_demo_apply_rate(?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setBigDecimal(1, amount);
            printDecimalResult(statement, "Amount with default rate");
        }
    }

    private static void callDefaultRateFunction(
            Connection connection, BigDecimal amount, BigDecimal rate)
            throws SQLException {
        String sql = "SELECT jdbc_demo_apply_rate(?, ?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setBigDecimal(1, amount);
            statement.setBigDecimal(2, rate);
            printDecimalResult(statement, "Amount with supplied rate");
        }
    }

    private static void printDecimalResult(
            PreparedStatement statement, String label) throws SQLException {
        try (ResultSet resultSet = statement.executeQuery()) {
            if (resultSet.next()) {
                System.out.println(label + ": " + resultSet.getBigDecimal(1));
            }
        }
    }

    private static void callValidatedFunction(
            Connection connection, Integer quantity) throws SQLException {
        String sql = "SELECT jdbc_demo_validate_quantity(?)";

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            if (quantity == null) {
                statement.setNull(1, Types.INTEGER);
            } else {
                statement.setInt(1, quantity);
            }

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println(resultSet.getString(1));
                }
            }
        } catch (SQLException e) {
            System.out.println("Quantity validation failed: " + e.getMessage());
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Add another IN parameter to the discount function.
 * 2. Create a function with a default value for a text parameter.
 * 3. Pass SQL NULL using setNull() and observe the function's validation.
 * 4. Try named-argument notation in PostgreSQL SQL calls.
 *
 * Notes:
 * - PostgreSQL parameters are IN by default unless another mode is specified.
 * - Default arguments can be omitted when calling a function.
 * - Bind values with PreparedStatement; never concatenate untrusted input.
 * - Database exceptions are surfaced as SQLException through JDBC.
 * - This example uses PostgreSQL-specific PL/pgSQL and function syntax.
 */
