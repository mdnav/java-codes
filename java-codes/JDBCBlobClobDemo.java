import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

public class JDBCBlobClobDemo {

    // Update these settings for your local MySQL installation.
    private static final String URL =
            "jdbc:mysql://localhost:3306/college_db";
    private static final String USER = "root";
    private static final String PASSWORD = "your_password";

    public static void main(String[] args) {
        System.out.println("=== JDBC BLOB and CLOB Demo ===");

        String createTableSQL = """
                CREATE TABLE IF NOT EXISTS jdbc_large_objects (
                    id INT PRIMARY KEY,
                    file_name VARCHAR(150) NOT NULL,
                    file_data LONGBLOB,
                    document_text LONGTEXT
                )
                """;

        String insertSQL = """
                INSERT INTO jdbc_large_objects
                    (id, file_name, file_data, document_text)
                VALUES (?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    file_name = VALUES(file_name),
                    file_data = VALUES(file_data),
                    document_text = VALUES(document_text)
                """;

        String selectSQL = """
                SELECT file_name, file_data, document_text
                FROM jdbc_large_objects
                WHERE id = ?
                """;

        // Demonstration binary content. Replace this with bytes read from a file
        // when storing an actual image or other binary document.
        byte[] imageBytes = {
                (byte) 0x89, 0x50, 0x4E, 0x47,
                0x0D, 0x0A, 0x1A, 0x0A
        };

        String document =
                "Java JDBC CLOB example. This text is stored as a large character object.";

        try (Connection connection =
                     DriverManager.getConnection(URL, USER, PASSWORD)) {

            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate(createTableSQL);
            }

            // Insert BLOB data using a binary stream and CLOB data using a reader.
            try (PreparedStatement insert =
                         connection.prepareStatement(insertSQL);
                 InputStream binaryInput = new ByteArrayInputStream(imageBytes);
                 Reader characterInput = new StringReader(document)) {

                insert.setInt(1, 601);
                insert.setString(2, "sample-image.png");
                insert.setBinaryStream(3, binaryInput, imageBytes.length);
                insert.setCharacterStream(4, characterInput, document.length());

                int rows = insert.executeUpdate();
                System.out.println("\nRows inserted or updated: " + rows);
            }

            // Retrieve the BLOB and CLOB using streams.
            try (PreparedStatement select =
                         connection.prepareStatement(selectSQL)) {

                select.setInt(1, 601);

                try (ResultSet resultSet = select.executeQuery()) {
                    if (resultSet.next()) {
                        System.out.println("\n--- Retrieved Database Objects ---");
                        System.out.println("File name: "
                                + resultSet.getString("file_name"));

                        try (InputStream binaryStream =
                                     resultSet.getBinaryStream("file_data")) {
                            byte[] retrievedBytes = readAllBytes(binaryStream);
                            System.out.println("BLOB byte count: "
                                    + retrievedBytes.length);
                            System.out.println("BLOB content matches: "
                                    + Arrays.equals(imageBytes, retrievedBytes));
                        }

                        try (Reader characterStream =
                                     resultSet.getCharacterStream("document_text")) {
                            String retrievedText = readAllCharacters(characterStream);
                            System.out.println("CLOB character count: "
                                    + retrievedText.length());
                            System.out.println("CLOB content: " + retrievedText);
                            System.out.println("CLOB content matches: "
                                    + document.equals(retrievedText));
                        }
                    } else {
                        System.out.println("No record found.");
                    }
                }
            }

        } catch (SQLException | IOException exception) {
            System.out.println("BLOB/CLOB operation failed: "
                    + exception.getMessage());
            System.out.println("Check MySQL, college_db, credentials, and Connector/J.");
        }

        System.out.println("\nBLOB and CLOB demonstration completed.");
    }

    private static byte[] readAllBytes(InputStream input) throws IOException {
        if (input == null) {
            return new byte[0];
        }

        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int bytesRead;

            while ((bytesRead = input.read(buffer)) != -1) {
                output.write(buffer, 0, bytesRead);
            }

            return output.toByteArray();
        }
    }

    private static String readAllCharacters(Reader reader) throws IOException {
        if (reader == null) {
            return "";
        }

        StringBuilder result = new StringBuilder();
        char[] buffer = new char[4096];
        int charactersRead;

        while ((charactersRead = reader.read(buffer)) != -1) {
            result.append(buffer, 0, charactersRead);
        }

        return result.toString();
    }
}
