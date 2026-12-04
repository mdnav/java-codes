import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Scanner;

public class FileReadWrite {

    private static final Path FILE_PATH = Paths.get("sample.txt");

    // Creates or overwrites the file with the supplied text.
    private static void writeToFile(String text) throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(
                FILE_PATH,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            writer.write(text);
            writer.newLine();
        }
    }

    // Reads and displays all lines from the file.
    private static void readFromFile() throws IOException {
        if (!Files.exists(FILE_PATH)) {
            System.out.println("File does not exist yet. Write some content first.");
            return;
        }

        try (BufferedReader reader = Files.newBufferedReader(
                FILE_PATH, StandardCharsets.UTF_8)) {
            String line;
            boolean hasContent = false;

            while ((line = reader.readLine()) != null) {
                System.out.println(line);
                hasContent = true;
            }

            if (!hasContent) {
                System.out.println("The file is empty.");
            }
        }
    }

    // Appends text without deleting the existing file content.
    private static void appendToFile(String text) throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(
                FILE_PATH,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND)) {
            writer.write(text);
            writer.newLine();
        }
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);
        boolean running = true;

        System.out.println("=== Java File Read and Write Demo ===");
        System.out.println("File location: " + FILE_PATH.toAbsolutePath());

        while (running) {
            System.out.println("\n--- File Operations Menu ---");
            System.out.println("1. Write (overwrite file)");
            System.out.println("2. Read file");
            System.out.println("3. Append to file");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            String choice = scanner.nextLine().trim();

            try {
                switch (choice) {
                    case "1":
                        System.out.print("Enter text to write: ");
                        String writeText = scanner.nextLine();
                        writeToFile(writeText);
                        System.out.println("Content written successfully.");
                        break;

                    case "2":
                        System.out.println("\n--- File Contents ---");
                        readFromFile();
                        break;

                    case "3":
                        System.out.print("Enter text to append: ");
                        String appendText = scanner.nextLine();
                        appendToFile(appendText);
                        System.out.println("Content appended successfully.");
                        break;

                    case "0":
                        running = false;
                        System.out.println("Exiting file handling program.");
                        break;

                    default:
                        System.out.println("Invalid option. Choose 0, 1, 2, or 3.");
                }
            } catch (IOException exception) {
                System.out.println("File operation failed: " + exception.getMessage());
            }
        }

        scanner.close();
    }
}
