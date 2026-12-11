import java.io.StringReader;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.stream.StreamResult;
import javax.xml.transform.stream.StreamSource;

/**
 * Demonstrates JDBC SQLXML operations with PostgreSQL.
 *
 * Uses Connection.createSQLXML(), SQLXML.setString(), PreparedStatement.setSQLXML(),
 * ResultSet.getSQLXML(), and SQLXML.getString().
 *
 * Prerequisites:
 * 1. Add the PostgreSQL JDBC driver (org.postgresql:postgresql).
 * 2. Create a PostgreSQL database named college_db.
 * 3. Configure DB_URL, DB_USER, and DB_PASSWORD environment variables.
 *
 * Default URL: jdbc:postgresql://localhost:5432/college_db
 *
 * PostgreSQL supports XML columns. SQLXML behavior varies by database/driver.
 */
public class JDBCSQLXMLDemo {

    private static final String DB_URL = setting(
            "DB_URL", "jdbc:postgresql://localhost:5432/college_db"
    );
    private static final String DB_USER = setting("DB_USER", "postgres");
    private static final String DB_PASSWORD = setting("DB_PASSWORD", "");

    private static final String TABLE_NAME = "jdbc_sqlxml_demo";

    public static void main(String[] args) {
        try (Connection connection =
                     DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {

            createTable(connection);
            saveStudentProfile(connection, 1, "Aarav",
                    "<profile><city>Hyderabad</city><skills>"
                            + "<skill>Java</skill><skill>SQL</skill>"
                            + "</skills></profile>");
            readStudentProfiles(connection);

        } catch (SQLException e) {
            System.err.println("Database operation failed: " + e.getMessage());
            System.err.println("SQLState: " + e.getSQLState());
            System.err.println("Vendor error code: " + e.getErrorCode());
        }
    }

    private static void createTable(Connection connection) throws SQLException {
        String sql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "id INTEGER PRIMARY KEY, "
                + "name VARCHAR(100) NOT NULL, "
                + "profile XML NOT NULL"
                + ")";

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void saveStudentProfile(
            Connection connection, int id, String name, String xmlText)
            throws SQLException {

        String sql = "INSERT INTO " + TABLE_NAME
                + " (id, name, profile) VALUES (?, ?, ?::xml) "
                + "ON CONFLICT (id) DO UPDATE SET "
                + "name = EXCLUDED.name, profile = EXCLUDED.profile";

        SQLXML sqlxml = connection.createSQLXML();

        try {
            sqlxml.setString(xmlText);

            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);
                statement.setString(2, name);
                statement.setSQLXML(3, sqlxml);

                System.out.println("Rows inserted or updated: "
                        + statement.executeUpdate());
            }
        } finally {
            sqlxml.free();
        }
    }

    private static void readStudentProfiles(Connection connection)
            throws SQLException {

        String sql = "SELECT id, name, profile FROM " + TABLE_NAME + " ORDER BY id";

        System.out.println("\nStudent XML profiles:");

        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {

            while (resultSet.next()) {
                SQLXML sqlxml = resultSet.getSQLXML("profile");

                try {
                    System.out.println("ID: " + resultSet.getInt("id"));
                    System.out.println("Name: " + resultSet.getString("name"));
                    System.out.println("XML: " + formatXml(sqlxml.getString()));
                    System.out.println();
                } finally {
                    sqlxml.free();
                }
            }
        }
    }

    private static String formatXml(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);

            var document = factory.newDocumentBuilder()
                    .parse(new org.xml.sax.InputSource(new StringReader(xml)));

            Transformer transformer = TransformerFactory.newInstance().newTransformer();
            transformer.setOutputProperty(OutputKeys.INDENT, "yes");

            StringWriter writer = new StringWriter();
            transformer.transform(new javax.xml.transform.dom.DOMSource(document),
                    new StreamResult(writer));
            return writer.toString();

        } catch (Exception e) {
            // Return the original text if pretty-printing is unavailable.
            return xml;
        }
    }

    private static String setting(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}

/*
 * Learning exercise:
 * 1. Add more XML elements, attributes, and nested structures.
 * 2. Try reading the XML through SQLXML.getSource() with a StreamSource.
 * 3. Test how malformed XML is handled by your database.
 *
 * Notes:
 * - SQLXML is a JDBC abstraction; database support differs.
 * - PostgreSQL uses the XML type and the explicit ?::xml cast in this example.
 * - Validate untrusted XML securely; disable external entity processing.
 * - Free SQLXML objects when finished.
 * - XML is useful for structured document data, but relational columns are
 *   often preferable for values that need frequent filtering and indexing.
 */
