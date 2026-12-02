import java.util.Arrays;
import java.util.Scanner;

public class SelectionSort {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Selection Sort ===");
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

        // Select the smallest remaining element and place it at position i.
        for (int i = 0; i < size - 1; i++) {
            int minimumIndex = i;

            for (int j = i + 1; j < size; j++) {
                if (numbers[j] < numbers[minimumIndex]) {
                    minimumIndex = j;
                }
            }

            if (minimumIndex != i) {
                int temp = numbers[i];
                numbers[i] = numbers[minimumIndex];
                numbers[minimumIndex] = temp;
            }

            System.out.println("After pass " + (i + 1) + ": "
                    + Arrays.toString(numbers));
        }

        System.out.println("\nSorted array (ascending): "
                + Arrays.toString(numbers));
        System.out.println("Time complexity: O(n^2)");

        scanner.close();
    }
}
