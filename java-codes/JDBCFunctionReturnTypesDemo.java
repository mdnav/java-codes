import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;

/**
 * Demonstrates PostgreSQL stored functions with different return types:
 * text, integer, date, and a table-like set of rows.
 *
 * The Java application invokes scalar functions with CallableStatement and
 * reads the set-returning function with a normal PreparedStatement/ResultSet.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 */
public class JDBCFunctionReturnTypesDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "jdbc_function_returns_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedTable(connection);
            createFunctions(connection);

            callTextFunction(connection, "Aarav");
            callIntegerFunction(connection, 12, 8);
            callDateFunction(connection);
            callTableFunction(connection);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createAndSeedTable(Connection connection)
            throws SQLException {
        String createSql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "id INTEGER PRIMARY KEY, "
                + "name VARCHAR(100) NOT NULL, "
                + "department VARCHAR(100) NOT NULL"
                + ")";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(createSql);
            statement.executeUpdate("DELETE FROM " + TABLE_NAME);
            statement.executeUpdate("INSERT INTO " + TABLE_NAME
                    + " (id, name, department) VALUES "
                    + "(1, 'Aarav', 'Computer Science'), "
                    + "(2, 'Diya', 'Electronics'), "
                    + "(3, 'Kabir', 'Mechanical')");
        }
    }

    private static void createFunctions(Connection connection)
            throws SQLException {
        String[] functionSql = {
                "CREATE OR REPLACE FUNCTION jdbc_demo_greeting(p_name TEXT) "
                        + "RETURNS TEXT LANGUAGE SQL AS $$ "
                        + "SELECT 'Hello, ' || p_name || '!' $$",

                "CREATE OR REPLACE FUNCTION jdbc_demo_add(p_a INTEGER, p_b INTEGER) "
                        + "RETURNS INTEGER LANGUAGE SQL AS $$ "
                        + "SELECT p_a + p_b $$",

                "CREATE OR REPLACE FUNCTION jdbc_demo_date() "
                        + "RETURNS DATE LANGUAGE SQL AS $$ "
                        + "SELECT CURRENT_DATE $$",

                "CREATE OR REPLACE FUNCTION jdbc_demo_students() "
                        + "RETURNS TABLE(id INTEGER, name VARCHAR, department VARCHAR) "
                        + "LANGUAGE SQL AS $$ "
                        + "SELECT s.id, s.name, s.department FROM "
                        + TABLE_NAME + " s ORDER BY s.id $$"
        };

        try (Statement statement = connection.createStatement()) {
            for (String sql : functionSql) {
                statement.execute(sql);
            }
        }
        System.out.println("Stored functions are ready.");
    }

    private static void callTextFunction(Connection connection, String name)
            throws SQLException {
        String sql = "{? = call jdbc_demo_greeting(?)}";

        try (CallableStatement call = connection.prepareCall(sql)) {
            call.registerOutParameter(1, Types.VARCHAR);
            call.setString(2, name);
            call.execute();

            System.out.println("Text return: " + call.getString(1));
        }
    }

    private static void callIntegerFunction(
            Connection connection, int first, int second) throws SQLException {
        String sql = "{? = call jdbc_demo_add(?, ?)}";

        try (CallableStatement call = connection.prepareCall(sql)) {
            call.registerOutParameter(1, Types.INTEGER);
            call.setInt(2, first);
            call.setInt(3, second);
            call.execute();

            int value = call.getInt(1);
            if (call.wasNull()) {
                System.out.println("Integer function returned SQL NULL.");
            } else {
                System.out.println("Integer return: " + value);
            }
        }
    }

    private static void callDateFunction(Connection connection) throws SQLException {
        String sql = "{? = call jdbc_demo_date()}";

        try (CallableStatement call = connection.prepareCall(sql)) {
            call.registerOutParameter(1, Types.DATE);
            call.execute();

            Date value = call.getDate(1);
            System.out.println("Date return: " + value);
        }
    }

    private static void callTableFunction(Connection connection) throws SQLException {
        String sql = "SELECT * FROM jdbc_demo_students()";

        System.out.println("\nRows returned by table-valued function:");

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {

            while (resultSet.next()) {
                System.out.printf("ID: %d | Name: %s | Department: %s%n",
                        resultSet.getInt("id"),
                        resultSet.getString("name"),
                        resultSet.getString("department"));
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
 * 1. Add a function that returns a DECIMAL value and retrieve it with getBigDecimal().
 * 2. Add a TIMESTAMP-returning function and inspect getTimestamp().
 * 3. Add a parameter to the table-valued function and bind it with a PreparedStatement.
 *
 * Notes:
 * - PostgreSQL supports scalar and set-returning functions.
 * - Scalar function return values can be retrieved with CallableStatement.
 * - Set-returning functions are conveniently queried with SELECT and ResultSet.
 * - JDBC escape-call syntax support can vary by driver; PostgreSQL JDBC supports
 *   the function-call form shown here.
 * - SQL types should be registered with matching java.sql.Types constants.
 */
