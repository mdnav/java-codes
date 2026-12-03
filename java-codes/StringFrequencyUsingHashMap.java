import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Scanner;

public class StringFrequencyUsingHashMap {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Character Frequency Using HashMap ===");
        System.out.print("Enter a string: ");
        String input = scanner.nextLine();

        if (input.isEmpty()) {
            System.out.println("The input string is empty.");
            scanner.close();
            return;
        }

        // LinkedHashMap preserves the order in which characters first appear.
        Map<Character, Integer> frequency = new LinkedHashMap<>();

        for (int i = 0; i < input.length(); i++) {
            char character = input.charAt(i);

            // Count spaces and all other characters, preserving case.
            frequency.put(character, frequency.getOrDefault(character, 0) + 1);
        }

        System.out.println("\nCharacter frequencies (case-sensitive):");
        for (Map.Entry<Character, Integer> entry : frequency.entrySet()) {
            char character = entry.getKey();
            String display = character == ' ' ? "[space]" : String.valueOf(character);

            System.out.println("'" + display + "' : " + entry.getValue());
        }

        scanner.close();
    }
}
