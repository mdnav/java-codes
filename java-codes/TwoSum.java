import java.util.Scanner;
import java.util.Arrays;

public class TwoSum {

    // Brute-force approach: checks every pair of distinct indices.
    // Time complexity: O(n^2); extra space: O(1).
    public static void findPairs(int[] numbers, int target) {
        boolean found = false;

        for (int i = 0; i < numbers.length - 1; i++) {
            for (int j = i + 1; j < numbers.length; j++) {
                if ((long) numbers[i] + numbers[j] == target) {
                    System.out.println("Pair found: " + numbers[i] + " + "
                            + numbers[j] + " = " + target
                            + " (indices " + i + " and " + j + ")");
                    found = true;
                }
            }
        }

        if (!found) {
            System.out.println("No pair adds up to the target.");
        }
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Two Sum Problem ===");
        System.out.print("Enter the number of array elements: ");
        int size = scanner.nextInt();

        if (size < 2) {
            System.out.println("Please enter at least two elements.");
            scanner.close();
            return;
        }

        int[] numbers = new int[size];

        System.out.println("Enter " + size + " integer elements:");
        for (int i = 0; i < size; i++) {
            System.out.print("Element " + i + ": ");
            numbers[i] = scanner.nextInt();
        }

        System.out.print("Enter the target sum: ");
        int target = scanner.nextInt();

        System.out.println("\nArray: " + Arrays.toString(numbers));
        System.out.println("Target: " + target);
        System.out.println("\nMatching pairs:");
        findPairs(numbers, target);

        scanner.close();
    }
}
