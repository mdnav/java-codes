import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;

/**
 * Demonstrates calling PostgreSQL functions with JDBC CallableStatement.
 *
 * The example creates a database function that accepts two integer inputs
 * and returns their sum. Java registers the return parameter, supplies the
 * input values, executes the function, and reads the returned value.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 */
public class JDBCCallableStatementFunctionDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String FUNCTION_NAME = "add_two_numbers_jdbc_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createFunction(connection);
            callFunction(connection, 25, 17);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createFunction(Connection connection) throws SQLException {
        String sql = "CREATE OR REPLACE FUNCTION " + FUNCTION_NAME
                + "(first_number INTEGER, second_number INTEGER) "
                + "RETURNS INTEGER AS $$ "
                + "BEGIN "
                + "RETURN first_number + second_number; "
                + "END; "
                + "$$ LANGUAGE plpgsql";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
            System.out.println("Database function is ready.");
        }
    }

    private static void callFunction(
            Connection connection, int firstNumber, int secondNumber)
            throws SQLException {

        // PostgreSQL JDBC uses {? = call function_name(?, ?)} for a
        // function with a return value.
        String sql = "{? = call " + FUNCTION_NAME + "(?, ?)}";

        try (CallableStatement callableStatement =
                     connection.prepareCall(sql)) {

            callableStatement.registerOutParameter(1, Types.INTEGER);
            callableStatement.setInt(2, firstNumber);
            callableStatement.setInt(3, secondNumber);

            callableStatement.execute();

            int result = callableStatement.getInt(1);
            if (callableStatement.wasNull()) {
                System.out.println("The function returned SQL NULL.");
            } else {
                System.out.println(firstNumber + " + " + secondNumber
                        + " = " + result);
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
 * 1. Change the function to multiply two numbers.
 * 2. Add a third input parameter.
 * 3. Return a different SQL type and register the matching java.sql.Types value.
 * 4. Try a function that returns NULL and inspect CallableStatement.wasNull().
 *
 * Notes:
 * - CallableStatement is used to invoke stored procedures and functions.
 * - JDBC escape syntax and function-call support vary by database and driver.
 * - PostgreSQL JDBC supports function return values with {? = call ...}.
 * - Use parameter placeholders for values; do not concatenate user input into SQL.
 * - Register OUT parameters before executing the call.
 */
