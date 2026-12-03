import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;

public class LongestWord {

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Find the Longest Word ===");
        System.out.print("Enter a sentence: ");
        String sentence = scanner.nextLine().trim();

        if (sentence.isEmpty()) {
            System.out.println("Please enter a non-empty sentence.");
            scanner.close();
            return;
        }

        String[] words = sentence.split("\\s+");
        List<String> longestWords = new ArrayList<>();
        int maximumLength = 0;

        for (String word : words) {
            // Remove punctuation only from the beginning and end of each token.
            String cleanedWord = word.replaceAll(
                    "^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$", "");

            if (cleanedWord.isEmpty()) {
                continue;
            }

            int currentLength = cleanedWord.length();

            if (currentLength > maximumLength) {
                maximumLength = currentLength;
                longestWords.clear();
                longestWords.add(cleanedWord);
            } else if (currentLength == maximumLength) {
                longestWords.add(cleanedWord);
            }
        }

        if (longestWords.isEmpty()) {
            System.out.println("No words were found in the sentence.");
        } else {
            System.out.println("\nLongest word length: " + maximumLength);
            if (longestWords.size() == 1) {
                System.out.println("Longest word: " + longestWords.get(0));
            } else {
                System.out.println("Longest words (tie): " + longestWords);
            }
        }

        scanner.close();
    }
}
