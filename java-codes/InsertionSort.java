import java.util.Arrays;
import java.util.Scanner;

public class InsertionSort {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Insertion Sort ===");
        System.out.print("Enter the number of elements: ");
        int size = scanner.nextInt();

        if (size <= 0) {
            System.out.println("Array size must be greater than zero.");
            scanner.close();
            return;
        }

        int[] numbers = new int[size];

        System.out.println("Enter " + size + " integer elements:");
        for (int i = 0; i < size; i++) {
            System.out.print("Element " + (i + 1) + ": ");
            numbers[i] = scanner.nextInt();
        }

        System.out.println("\nOriginal array: " + Arrays.toString(numbers));

        // Build the sorted portion one element at a time.
        for (int i = 1; i < size; i++) {
            int key = numbers[i];
            int j = i - 1;

            // Shift elements greater than key one position to the right.
            while (j >= 0 && numbers[j] > key) {
                numbers[j + 1] = numbers[j];
                j--;
            }

            numbers[j + 1] = key;

            System.out.println("After pass " + i + ": "
                    + Arrays.toString(numbers));
        }

        System.out.println("\nSorted array (ascending): "
                + Arrays.toString(numbers));
        System.out.println("Best-case time complexity: O(n)");
        System.out.println("Average and worst-case time complexity: O(n^2)");

        scanner.close();
    }
}
