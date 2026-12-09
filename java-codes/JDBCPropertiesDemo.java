import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

public class JDBCPropertiesDemo {

    private static final String DEFAULT_CONFIG_FILE = "db.properties";

    public static void main(String[] args) {
        System.out.println("=== JDBC Properties Demo ===");

        String configFile = args.length > 0
                ? args[0]
                : DEFAULT_CONFIG_FILE;

        Properties properties = new Properties();

        // Load database configuration from an external properties file.
        try (InputStream input = new FileInputStream(configFile)) {
            properties.load(input);
            System.out.println("Configuration loaded from: " + configFile);

        } catch (IOException exception) {
            System.out.println("Could not load configuration file: "
                    + configFile);
            System.out.println("Reason: " + exception.getMessage());
            System.out.println("\nCreate a db.properties file using the example");
            System.out.println("provided in the comments at the bottom of this source.");
            return;
        }

        // Read configuration values. Never print the password.
        String url = properties.getProperty("db.url");
        String username = properties.getProperty("db.username");
        String password = properties.getProperty("db.password");

        if (isBlank(url) || isBlank(username) || password == null) {
            System.out.println("Configuration is incomplete.");
            System.out.println("Required keys: db.url, db.username, db.password");
            return;
        }

        System.out.println("\n--- Loaded Configuration ---");
        System.out.println("Database URL: " + url);
        System.out.println("Database username: " + username);
        System.out.println("Database password: [hidden]");

        // Establish the JDBC connection using external configuration.
        try (Connection connection =
                     DriverManager.getConnection(url, username, password)) {

            System.out.println("\nDatabase connection successful!");
            System.out.println("Database: "
                    + connection.getMetaData().getDatabaseProductName());
            System.out.println("Database version: "
                    + connection.getMetaData().getDatabaseProductVersion());

        } catch (SQLException exception) {
            System.out.println("\nDatabase connection failed.");
            System.out.println("Reason: " + exception.getMessage());
            System.out.println("Check the URL, credentials, database server,");
            System.out.println("and MySQL Connector/J dependency.");
        }

        System.out.println("\nJDBC Properties demonstration completed.");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

/*
 * Example db.properties file (create it separately beside the program):
 *
 * db.url=jdbc:mysql://localhost:3306/college_db
 * db.username=root
 * db.password=replace_with_your_local_password
 *
 * Keep db.properties out of public Git repositories. Add it to .gitignore.
 *
 * Example .gitignore entry:
 * db.properties
 *
 * Run with the default filename:
 * java JDBCPropertiesDemo
 *
 * Or provide a different configuration file:
 * java JDBCPropertiesDemo /path/to/local-db.properties
 */