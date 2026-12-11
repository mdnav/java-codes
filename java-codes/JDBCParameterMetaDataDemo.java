import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;

/**
 * Demonstrates JDBC ParameterMetaData for a PreparedStatement.
 *
 * ParameterMetaData can report information about the placeholders (?) in a
 * prepared statement, including parameter count, SQL type, type name, mode,
 * precision, scale, and nullability when supported by the driver.
 *
 * Important: Some drivers provide incomplete metadata until a statement is
 * prepared or executed. Support and returned values vary by database/driver.
 *
 * Prerequisites:
 * 1. Add MySQL Connector/J to the classpath.
 * 2. Create database college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 */
public class JDBCParameterMetaDataDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:mysql://localhost:3306/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "root");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    public static void main(String[] args) {
        String sql = "SELECT id, name FROM students WHERE department = ? AND age >= ?";

        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
             PreparedStatement statement = connection.prepareStatement(sql)) {

            ParameterMetaData metadata = statement.getParameterMetaData();

            System.out.println("Prepared SQL: " + sql);
            System.out.println("Parameter count: " + metadata.getParameterCount());

            for (int index = 1; index <= metadata.getParameterCount(); index++) {
                System.out.println("\nParameter " + index + ":");
                printParameter(metadata, index);
            }

            // Bind values to show that parameter metadata and parameter values
            // are separate concepts.
            statement.setString(1, "Computer Science");
            statement.setInt(2, 18);

            System.out.println("\nParameter values were bound successfully.");

        } catch (SQLException e) {
            System.err.println("JDBC operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void printParameter(ParameterMetaData metadata, int index)
            throws SQLException {
        System.out.println("SQL type code: " + metadata.getParameterType(index));
        System.out.println("SQL type name: " + metadata.getParameterTypeName(index));
        System.out.println("Java class name: " + metadata.getParameterClassName(index));
        System.out.println("Precision: " + metadata.getPrecision(index));
        System.out.println("Scale: " + metadata.getScale(index));
        System.out.println("Nullable: " + nullableName(metadata.isNullable(index)));
        System.out.println("Mode: " + modeName(metadata.getParameterMode(index)));
        System.out.println("Signed numeric value: " + metadata.isSigned(index));
    }

    private static String nullableName(int value) {
        switch (value) {
            case ParameterMetaData.parameterNoNulls:
                return "parameterNoNulls";
            case ParameterMetaData.parameterNullable:
                return "parameterNullable";
            case ParameterMetaData.parameterNullableUnknown:
                return "parameterNullableUnknown";
            default:
                return "Unknown (" + value + ")";
        }
    }

    private static String modeName(int value) {
        switch (value) {
            case ParameterMetaData.parameterModeIn:
                return "IN";
            case ParameterMetaData.parameterModeOut:
                return "OUT";
            case ParameterMetaData.parameterModeInOut:
                return "INOUT";
            case ParameterMetaData.parameterModeUnknown:
                return "UNKNOWN";
            default:
                return "Unknown (" + value + ")";
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Change the SQL to include three or more placeholders.
 * 2. Compare the reported SQL type and Java class for String and numeric values.
 * 3. Try the same code with another JDBC driver and compare metadata support.
 *
 * Notes:
 * - Parameter indexes start at 1, not 0.
 * - ParameterMetaData describes placeholders; it does not reveal bound values.
 * - Metadata can be incomplete or unsupported for some statements/drivers.
 * - The example expects a students table with id, name, department, and age
 *   columns. Change the SQL to match your own schema.
 */
