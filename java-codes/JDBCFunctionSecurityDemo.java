import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Demonstrates security practices when calling PostgreSQL stored functions
 * from JDBC:
 * - Bind values with PreparedStatement instead of concatenating SQL.
 * - Validate input inside the database function.
 * - Use SECURITY INVOKER so the function runs with the caller's privileges.
 * - Inspect the connected database user and function execution privileges.
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 */
public class JDBCFunctionSecurityDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "jdbc_function_security_demo";
    private static final String FUNCTION_NAME = "jdbc_demo_find_student";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createAndSeedTable(connection);
            createSecureFunction(connection);

            showConnectionIdentity(connection);
            callFunctionSafely(connection, "Aarav");
            callFunctionSafely(connection, "Aarav' OR '1'='1");
            inspectFunctionPrivilege(connection);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createAndSeedTable(Connection connection)
            throws SQLException {
        String createSql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "student_id INTEGER PRIMARY KEY, "
                + "student_name VARCHAR(100) NOT NULL"
                + ")";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(createSql);
            statement.executeUpdate("DELETE FROM " + TABLE_NAME);
            statement.executeUpdate("INSERT INTO " + TABLE_NAME
                    + " (student_id, student_name) VALUES "
                    + "(1, 'Aarav'), (2, 'Diya'), (3, 'Kabir')");
        }
    }

    private static void createSecureFunction(Connection connection)
            throws SQLException {
        String sql = "CREATE OR REPLACE FUNCTION " + FUNCTION_NAME
                + "(p_name TEXT) "
                + "RETURNS TABLE(student_id INTEGER, student_name VARCHAR) "
                + "LANGUAGE plpgsql "
                + "SECURITY INVOKER "
                + "SET search_path = pg_catalog, public "
                + "AS $$ "
                + "BEGIN "
                + "IF p_name IS NULL OR length(trim(p_name)) = 0 THEN "
                + "RAISE EXCEPTION USING ERRCODE = '22023', "
                + "MESSAGE = 'Student name must not be empty'; "
                + "END IF; "
                + "RETURN QUERY SELECT s.student_id, s.student_name "
                + "FROM public." + TABLE_NAME + " AS s "
                + "WHERE s.student_name = p_name; "
                + "END; $$";

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
            System.out.println("SECURITY INVOKER function is ready.");
        }
    }

    private static void showConnectionIdentity(Connection connection)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();

        System.out.println("\nDatabase: " + metadata.getDatabaseProductName());
        System.out.println("Connected user: " + metadata.getUserName());

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "SELECT current_user, session_user")) {
            if (resultSet.next()) {
                System.out.println("Effective role: " + resultSet.getString(1));
                System.out.println("Session role: " + resultSet.getString(2));
            }
        }
    }

    private static void callFunctionSafely(Connection connection, String name)
            throws SQLException {
        // The input is data, not SQL syntax. Even SQL-looking text is treated
        // as a literal value because it is bound through a placeholder.
        String sql = "SELECT student_id, student_name FROM "
                + FUNCTION_NAME + "(?)";

        System.out.println("\nSearching for: " + name);

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, name);

            try (ResultSet resultSet = statement.executeQuery()) {
                boolean found = false;

                while (resultSet.next()) {
                    found = true;
                    System.out.printf("ID: %d | Name: %s%n",
                            resultSet.getInt("student_id"),
                            resultSet.getString("student_name"));
                }

                if (!found) {
                    System.out.println("No matching student. No SQL was injected.");
                }
            }
        }
    }

    private static void inspectFunctionPrivilege(Connection connection)
            throws SQLException {
        String sql = "SELECT has_function_privilege(current_user, "
                + "to_regprocedure('" + FUNCTION_NAME + "(text)'), 'EXECUTE')";

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            if (resultSet.next()) {
                System.out.println("\nCurrent user can execute function: "
                        + resultSet.getBoolean(1));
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
 * 1. Call the function with an empty string and inspect SQLSTATE 22023.
 * 2. Create a least-privilege database role and grant only the table/function
 *    permissions required by your application.
 * 3. Test the function while connected as that restricted role.
 *
 * Security notes:
 * - PreparedStatement protects bound values; it cannot bind table or column names.
 * - Never concatenate untrusted input into SQL identifiers or SQL fragments.
 * - SECURITY INVOKER is the PostgreSQL default and uses the caller's privileges.
 * - SECURITY DEFINER runs with the function owner's privileges and requires
 *   additional care: use a trusted fixed search_path, qualify object names,
 *   restrict EXECUTE privileges, and review every operation in the function.
 * - Do not connect production applications as a database superuser.
 * - Store credentials outside source code, use TLS where appropriate, and
 *   grant the application only the permissions it needs.
 */
