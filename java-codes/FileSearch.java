import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Scanner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class FileSearch {

    private static void searchFile(Path filePath, String searchTerm,
                                   boolean caseSensitive) throws IOException {
        if (!Files.exists(filePath)) {
            System.out.println("File not found: " + filePath.toAbsolutePath());
            return;
        }

        if (!Files.isRegularFile(filePath)) {
            System.out.println("The specified path is not a regular file.");
            return;
        }

        int totalOccurrences = 0;
        int matchingLines = 0;

        int flags = caseSensitive ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
        Pattern pattern = Pattern.compile(Pattern.quote(searchTerm), flags);

        try (BufferedReader reader = Files.newBufferedReader(
                filePath, StandardCharsets.UTF_8)) {
            String line;
            int lineNumber = 0;

            while ((line = reader.readLine()) != null) {
                lineNumber++;
                Matcher matcher = pattern.matcher(line);
                int occurrencesInLine = 0;

                while (matcher.find()) {
                    occurrencesInLine++;
                }

                if (occurrencesInLine > 0) {
                    matchingLines++;
                    totalOccurrences += occurrencesInLine;
                    System.out.println("Line " + lineNumber + " ("
                            + occurrencesInLine + " match(es)): " + line);
                }
            }
        }

        System.out.println("\n--- Search Summary ---");
        System.out.println("Matching lines: " + matchingLines);
        System.out.println("Total occurrences: " + totalOccurrences);

        if (totalOccurrences == 0) {
            System.out.println("No matches found for: " + searchTerm);
        }
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== File Search Utility ===");
        System.out.print("Enter file path: ");
        String pathInput = scanner.nextLine().trim();

        System.out.print("Enter word or phrase to search: ");
        String searchTerm = scanner.nextLine();

        if (pathInput.isEmpty() || searchTerm.isEmpty()) {
            System.out.println("File path and search term cannot be empty.");
            scanner.close();
            return;
        }

        System.out.println("\nChoose search mode:");
        System.out.println("1. Case-sensitive");
        System.out.println("2. Case-insensitive");
        System.out.print("Enter choice (1 or 2): ");
        String choice = scanner.nextLine().trim();

        if (!choice.equals("1") && !choice.equals("2")) {
            System.out.println("Invalid search mode.");
            scanner.close();
            return;
        }

        Path filePath = Paths.get(pathInput);

        try {
            searchFile(filePath, searchTerm, choice.equals("1"));
        } catch (IOException exception) {
            System.out.println("File reading failed: " + exception.getMessage());
        } catch (SecurityException exception) {
            System.out.println("Access denied: " + exception.getMessage());
        }

        scanner.close();
    }
}
