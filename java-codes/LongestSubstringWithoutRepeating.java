import java.util.HashMap;
import java.util.Map;
import java.util.Scanner;

public class LongestSubstringWithoutRepeating {

    // Sliding-window solution using the last seen index of each character.
    // Time complexity: O(n) expected; space complexity: O(k), where k is
    // the number of distinct UTF-16 char values in the input.
    public static String findLongestSubstring(String input) {
        Map<Character, Integer> lastSeen = new HashMap<>();

        int windowStart = 0;
        int bestStart = 0;
        int bestLength = 0;

        for (int windowEnd = 0; windowEnd < input.length(); windowEnd++) {
            char current = input.charAt(windowEnd);

            if (lastSeen.containsKey(current)
                    && lastSeen.get(current) >= windowStart) {
                windowStart = lastSeen.get(current) + 1;
            }

            lastSeen.put(current, windowEnd);

            int currentLength = windowEnd - windowStart + 1;
            if (currentLength > bestLength) {
                bestLength = currentLength;
                bestStart = windowStart;
            }
        }

        return input.substring(bestStart, bestStart + bestLength);
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Longest Substring Without Repeating Characters ===");
        System.out.print("Enter a string: ");
        String input = scanner.nextLine();

        String longest = findLongestSubstring(input);

        System.out.println("\nLongest substring: " + longest);
        System.out.println("Length: " + longest.length());
        System.out.println("Time complexity: O(n) expected");
        System.out.println("Space complexity: O(k)");

        scanner.close();
    }
}
