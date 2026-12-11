import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates PostgreSQL REF_CURSOR values with JDBC.
 *
 * A PostgreSQL function opens a named cursor and returns its reference.
 * The Java application fetches rows from that cursor inside the same
 * transaction, then commits the transaction.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 */
public class JDBCRefCursorDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "jdbc_refcursor_demo";
    private static final String FUNCTION_NAME = "open_jdbc_refcursor_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedTable(connection);
            createCursorFunction(connection);
            fetchStudentsUsingRefCursor(connection);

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

    private static void createCursorFunction(Connection connection)
            throws SQLException {
        String functionSql = "CREATE OR REPLACE FUNCTION " + FUNCTION_NAME
                + "() RETURNS refcursor AS $$ "
                + "DECLARE student_cursor refcursor; "
                + "BEGIN "
                + "OPEN student_cursor FOR SELECT id, name, department FROM "
                + TABLE_NAME + " ORDER BY id; "
                + "RETURN student_cursor; "
                + "END; "
                + "$$ LANGUAGE plpgsql";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(functionSql);
        }
    }

    private static void fetchStudentsUsingRefCursor(Connection connection)
            throws SQLException {
        boolean originalAutoCommit = connection.getAutoCommit();

        try {
            // PostgreSQL cursors are transaction-scoped by default.
            connection.setAutoCommit(false);

            String cursorName;
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery(
                         "SELECT " + FUNCTION_NAME + "()")) {

                if (!resultSet.next()) {
                    throw new SQLException("The cursor function returned no result.");
                }

                cursorName = resultSet.getString(1);
            }

            // Cursor names are returned by the database. Validate before
            // incorporating the identifier into FETCH SQL.
            if (cursorName == null || !cursorName.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new SQLException("Unexpected cursor name returned by database.");
            }

            System.out.println("Opened cursor: " + cursorName);
            System.out.println("\nRows fetched through REF_CURSOR:");

            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(
                         "FETCH ALL FROM \"" + cursorName + "\"")) {

                while (rows.next()) {
                    System.out.printf("ID: %d | Name: %s | Department: %s%n",
                            rows.getInt("id"),
                            rows.getString("name"),
                            rows.getString("department"));
                }
            }

            connection.commit();
            System.out.println("\nTransaction committed; cursor is closed.");

        } catch (SQLException e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            throw e;

        } finally {
            connection.setAutoCommit(originalAutoCommit);
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Change the SELECT query inside the PL/pgSQL function.
 * 2. Add a function parameter and use it to filter the returned rows.
 * 3. Fetch only part of the cursor using FETCH FORWARD n.
 *
 * Notes:
 * - REF_CURSOR support and syntax are database-specific; this example is for
 *   PostgreSQL and uses a PL/pgSQL function.
 * - PostgreSQL cursors normally exist only within the transaction that opened
 *   them, so auto-commit must be disabled while fetching.
 * - Consume the cursor before committing or rolling back.
 * - The returned cursor identifier is validated before being used as an SQL
 *   identifier because JDBC placeholders cannot bind identifiers.
 */
