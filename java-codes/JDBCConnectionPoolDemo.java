import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public class JDBCConnectionPoolDemo {

    // Update these settings for your local MySQL installation.
    private static final String JDBC_URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USERNAME = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC Connection Pool Demo (HikariCP) ===");

        // Configure the HikariCP connection pool.
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(JDBC_URL);
        config.setUsername(USERNAME);
        config.setPassword(PASSWORD);

        config.setMaximumPoolSize(5);
        config.setMinimumIdle(2);
        config.setConnectionTimeout(30000);
        config.setIdleTimeout(600000);
        config.setMaxLifetime(1800000);
        config.setPoolName("CollegeDatabasePool");

        // HikariDataSource creates and manages reusable database connections.
        try (HikariDataSource dataSource = new HikariDataSource(config)) {

            System.out.println("\nConnection pool started.");
            System.out.println("Pool name: " + dataSource.getPoolName());
            System.out.println("Maximum pool size: "
                    + dataSource.getMaximumPoolSize());
            System.out.println("Minimum idle connections: "
                    + dataSource.getMinimumIdle());

            // Borrow a connection from the pool.
            // Closing it returns it to the pool instead of destroying it.
            try (Connection connection = dataSource.getConnection()) {
                System.out.println("\nConnection acquired from pool.");

                try (Statement statement = connection.createStatement();
                     ResultSet resultSet =
                             statement.executeQuery("SELECT DATABASE(), VERSION()")) {

                    if (resultSet.next()) {
                        System.out.println("Connected database: "
                                + resultSet.getString(1));
                        System.out.println("MySQL version: "
                                + resultSet.getString(2));
                    }
                }

                System.out.println("Connection is closed? "
                        + connection.isClosed());
            }

            System.out.println("\nConnection returned to the pool.");

            // Borrow another connection to demonstrate pool reuse.
            try (Connection connection = dataSource.getConnection()) {
                System.out.println("Another connection acquired successfully.");
                System.out.println("Connection valid: "
                        + connection.isValid(2));
            }

            System.out.println("\nPool demonstration completed.");

        } catch (SQLException exception) {
            System.out.println("Database operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        } catch (RuntimeException exception) {
            System.out.println("Connection pool could not start: "
                    + exception.getMessage());
            System.out.println("Check that HikariCP and MySQL Connector/J are dependencies.");
        }

        // The try-with-resources block closes the data source and its pool.
        System.out.println("Connection pool closed.");
    }
}
