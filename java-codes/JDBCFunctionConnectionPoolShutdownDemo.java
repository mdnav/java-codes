/*
 * Program 181: JDBC Function Connection Pool Shutdown Demo
 *
 * Dependencies (Maven):
 *   com.zaxxer:HikariCP
 *   org.postgresql:postgresql
 *
 * Environment variables:
 *   DB_URL      (example: jdbc:postgresql://localhost:5432/mydatabase)
 *   DB_USER
 *   DB_PASSWORD
 *
 * PostgreSQL function:
 *   CREATE OR REPLACE FUNCTION calculate_value(input_value INTEGER)
 *   RETURNS INTEGER
 *   LANGUAGE SQL
 *   IMMUTABLE
 *   AS $$ SELECT input_value * 10; $$;
 *
 * Demonstrates an orderly application shutdown:
 *   1. Stop accepting new worker tasks.
 *   2. Allow the submitted task to finish and return its connection.
 *   3. Close the HikariCP data source.
 *   4. Confirm that borrowing a connection after closure fails.
 *
 * This example deliberately closes the pool only after the worker has
 * completed. It therefore demonstrates graceful application-level
 * shutdown, not forced shutdown while work is still using a connection.
 */

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class JDBCFunctionConnectionPoolShutdownDemo {

    public static void main(String[] args) {
        String jdbcUrl = System.getenv("DB_URL");
        String username = System.getenv("DB_USER");
        String password = System.getenv("DB_PASSWORD");

        if (isBlank(jdbcUrl) || isBlank(username) || password == null) {
            System.err.println("Set DB_URL, DB_USER, and DB_PASSWORD before running.");
            return;
        }

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(3);
        config.setPoolName("ShutdownDemoPool");

        ExecutorService executor = Executors.newSingleThreadExecutor();
        HikariDataSource dataSource = new HikariDataSource(config);
        CountDownLatch connectionBorrowed = new CountDownLatch(1);

        try {
            System.out.println("Pool created. Is closed? " + dataSource.isClosed());

            Future<?> worker = executor.submit(() -> {
                try (Connection connection = dataSource.getConnection()) {
                    connectionBorrowed.countDown();
                    System.out.println("Worker borrowed a connection.");

                    // Simulate a small unit of work while holding the connection.
                    Thread.sleep(1500);

                    try (PreparedStatement statement =
                                 connection.prepareStatement("SELECT calculate_value(?)")) {
                        statement.setInt(1, 12);

                        try (ResultSet resultSet = statement.executeQuery()) {
                            if (resultSet.next()) {
                                System.out.println("Database function result: "
                                        + resultSet.getInt(1));
                            }
                        }
                    }

                    System.out.println("Worker finished; connection will be returned.");
                } catch (SQLException e) {
                    throw new RuntimeException("Worker database operation failed.", e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Worker was interrupted.", e);
                }
            });

            // Wait until the worker has borrowed a connection before shutdown begins.
            if (!connectionBorrowed.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Worker did not borrow a connection in time.");
            }

            System.out.println("\nBeginning orderly application shutdown...");

            // Stop accepting new tasks, then let already-submitted work finish.
            executor.shutdown();

            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                System.err.println("Worker did not finish in time; requesting cancellation.");
                worker.cancel(true);
                executor.shutdownNow();

                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    System.err.println("Executor did not terminate cleanly.");
                }
            }

            // Surface any worker exception before closing the pool.
            if (worker.isDone() && !worker.isCancelled()) {
                worker.get();
            }

            System.out.println("All submitted work has finished.");
        } catch (Exception e) {
            System.err.println("Shutdown sequence encountered an error: " + e.getMessage());
            e.printStackTrace();
        } finally {
            // Close the pool after application work has stopped.
            if (!executor.isShutdown()) {
                executor.shutdown();
            }
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }

            dataSource.close();
            System.out.println("Pool closed. Is closed? " + dataSource.isClosed());

            // A closed data source cannot provide new connections.
            try {
                dataSource.getConnection();
                System.err.println("Unexpected: a connection was obtained after pool closure.");
            } catch (SQLException expected) {
                System.out.println("Expected result: connection request after close failed.");
                System.out.println("Reason: " + expected.getMessage());
            }
        }

        System.out.println("\nConnection pool shutdown demo completed.");
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
