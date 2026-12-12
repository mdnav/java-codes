import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates PostgreSQL function exception handling through JDBC.
 *
 * The PostgreSQL function raises custom exceptions with explicit SQLSTATE
 * values. Java catches SQLException and inspects SQLState, vendor code,
 * message, and chained exceptions.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 */
public class JDBCFunctionExceptionHandlingDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String FUNCTION_NAME = "jdbc_demo_safe_divide";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createFunction(connection);

            callDivideFunction(connection, 20, 4);
            callDivideFunction(connection, 20, 0);
            callDivideFunction(connection, -5, 2);
            callDivideFunction(connection, 10, 2);

        } catch (SQLException e) {
            System.err.println("Database setup or connection failed.");
            printSQLException(e);
        }
    }

    private static void createFunction(Connection connection) throws SQLException {
        String sql = "CREATE OR REPLACE FUNCTION " + FUNCTION_NAME
                + "(p_numerator NUMERIC, p_denominator NUMERIC) "
                + "RETURNS NUMERIC LANGUAGE plpgsql AS $$ "
                + "BEGIN "
                + "IF p_numerator IS NULL OR p_denominator IS NULL THEN "
                + "RAISE EXCEPTION USING "
                + "ERRCODE = '22004', MESSAGE = 'Inputs cannot be NULL'; "
                + "END IF; "
                + "IF p_denominator = 0 THEN "
                + "RAISE EXCEPTION USING "
                + "ERRCODE = '22012', MESSAGE = 'Division by zero is not allowed'; "
                + "END IF; "
                + "IF p_numerator < 0 THEN "
                + "RAISE EXCEPTION USING "
                + "ERRCODE = 'P1001', MESSAGE = 'Numerator must not be negative'; "
                + "END IF; "
                + "RETURN p_numerator / p_denominator; "
                + "END; $$";

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
            System.out.println("Exception-handling function is ready.\n");
        }
    }

    private static void callDivideFunction(
            Connection connection, double numerator, double denominator) {
        String sql = "SELECT " + FUNCTION_NAME + "(?, ?)";

        System.out.println("Calling function with "
                + numerator + " / " + denominator);

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setBigDecimal(1, java.math.BigDecimal.valueOf(numerator));
            statement.setBigDecimal(2, java.math.BigDecimal.valueOf(denominator));

            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    System.out.println("Result: " + resultSet.getBigDecimal(1));
                }
            }

        } catch (SQLException e) {
            System.out.println("Function call failed; Java received a database error.");
            printSQLException(e);
        }

        System.out.println();
    }

    private static void printSQLException(SQLException exception) {
        SQLException current = exception;
        int index = 1;

        while (current != null) {
            System.err.println("SQLException #" + index);
            System.err.println("Message: " + current.getMessage());
            System.err.println("SQLState: " + current.getSQLState());
            System.err.println("Vendor error code: " + current.getErrorCode());

            String sqlState = current.getSQLState();
            if ("22012".equals(sqlState)) {
                System.err.println("Category: division by zero.");
            } else if ("22004".equals(sqlState)) {
                System.err.println("Category: NULL input is not permitted.");
            } else if ("P1001".equals(sqlState)) {
                System.err.println("Category: application-defined validation error.");
            }

            current = current.getNextException();
            index++;
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Add another custom error using a five-character SQLSTATE.
 * 2. Raise a warning instead of an exception and inspect driver behavior.
 * 3. Catch SQLState categories separately in Java.
 *
 * Notes:
 * - PostgreSQL SQLSTATE 22012 represents division by zero.
 * - SQLSTATE 22004 represents null value not allowed.
 * - P1001 is an application-defined SQLSTATE in the user-defined class.
 * - SQLException.getSQLState() is more reliable for classification than
 *   parsing localized error-message text.
 * - Do not expose raw database errors or sensitive details to end users in
 *   production; log diagnostics securely and return safe application errors.
 */
