import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;

/**
 * Demonstrates calling a PostgreSQL stored procedure with JDBC.
 *
 * The procedure accepts:
 * - IN: an input amount.
 * - INOUT: a running total that the procedure updates.
 * - OUT: a status message.
 *
 * PostgreSQL procedures with OUT/INOUT parameters return a result row.
 * With the PostgreSQL JDBC driver, use a SELECT-style CALL statement and
 * read the returned values from the ResultSet.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 */
public class JDBCCallableStatementProcedureDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String PROCEDURE_NAME = "update_running_total_jdbc_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createProcedure(connection);
            callProcedure(connection, 25, 100);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createProcedure(Connection connection) throws SQLException {
        String dropSql = "DROP PROCEDURE IF EXISTS " + PROCEDURE_NAME
                + "(INTEGER, INTEGER)";

        String createSql = "CREATE PROCEDURE " + PROCEDURE_NAME
                + "(IN amount INTEGER, INOUT running_total INTEGER, "
                + "OUT status_message TEXT) "
                + "LANGUAGE plpgsql AS $$ "
                + "BEGIN "
                + "running_total := running_total + amount; "
                + "status_message := 'Running total updated successfully'; "
                + "END; "
                + "$$";

        try (Statement statement = connection.createStatement()) {
            statement.execute(dropSql);
            statement.execute(createSql);
            System.out.println("Stored procedure is ready.");
        }
    }

    private static void callProcedure(
            Connection connection, int amount, int initialTotal)
            throws SQLException {

        String sql = "CALL " + PROCEDURE_NAME + "(?, ?, ?)";

        try (CallableStatement callableStatement = connection.prepareCall(sql)) {
            callableStatement.setInt(1, amount);
            callableStatement.setInt(2, initialTotal);
            callableStatement.registerOutParameter(2, Types.INTEGER);
            callableStatement.registerOutParameter(3, Types.VARCHAR);

            boolean hasResultSet = callableStatement.execute();

            // PostgreSQL returns OUT/INOUT procedure values as a result row.
            if (hasResultSet) {
                try (var resultSet = callableStatement.getResultSet()) {
                    if (resultSet != null && resultSet.next()) {
                        int updatedTotal = resultSet.getInt(1);
                        boolean totalWasNull = resultSet.wasNull();
                        String status = resultSet.getString(2);

                        if (totalWasNull) {
                            System.out.println("Updated total is SQL NULL.");
                        } else {
                            System.out.println("Updated running total: "
                                    + updatedTotal);
                        }
                        System.out.println("Status: " + status);
                        return;
                    }
                }
            }

            // Some driver/procedure combinations expose OUT values through
            // registered parameters instead of a result row.
            int updatedTotal = callableStatement.getInt(2);
            String status = callableStatement.getString(3);

            System.out.println("Updated running total: " + updatedTotal);
            System.out.println("Status: " + status);
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Add another IN parameter to the procedure.
 * 2. Add a second OUT parameter and read it from the returned result row.
 * 3. Change the calculation to subtract or multiply the amount.
 *
 * Notes:
 * - IN supplies a value to the procedure.
 * - OUT returns a value from the procedure.
 * - INOUT supplies an initial value and returns its modified value.
 * - PostgreSQL procedure OUT/INOUT handling differs from some other databases.
 * - JDBC CallableStatement support and result handling are driver-specific.
 * - Do not assume every database uses the same CALL syntax or OUT parameter
 *   retrieval convention; consult the JDBC driver documentation.
 */
