import java.util.Arrays;
import java.util.Scanner;

public class BinarySearchRecursive {

    // Recursive binary search on an ascending, sorted array.
    // Returns the index of the target, or -1 if it is not found.
    public static int binarySearch(int[] numbers, int left, int right, int target) {
        if (left > right) {
            return -1;
        }

        // This calculation avoids overflow compared with (left + right) / 2.
        int middle = left + (right - left) / 2;

        if (numbers[middle] == target) {
            return middle;
        }

        if (target < numbers[middle]) {
            return binarySearch(numbers, left, middle - 1, target);
        }

        return binarySearch(numbers, middle + 1, right, target);
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Recursive Binary Search ===");
        System.out.print("Enter the number of elements: ");
        int size = scanner.nextInt();

        if (size <= 0) {
            System.out.println("Array size must be greater than zero.");
            scanner.close();
            return;
        }

        int[] numbers = new int[size];

        System.out.println("Enter " + size + " integers in ascending order:");
        for (int i = 0; i < size; i++) {
            System.out.print("Element " + i + ": ");
            numbers[i] = scanner.nextInt();

            if (i > 0 && numbers[i] < numbers[i - 1]) {
                System.out.println("Error: The values must be in ascending order.");
                scanner.close();
                return;
            }
        }

        System.out.print("Enter the value to search for: ");
        int target = scanner.nextInt();

        System.out.println("\nSorted array: " + Arrays.toString(numbers));

        int result = binarySearch(numbers, 0, size - 1, target);

        if (result == -1) {
            System.out.println(target + " was not found in the array.");
        } else {
            System.out.println(target + " was found at index " + result + ".");
        }

        System.out.println("Time complexity: O(log n)");
        System.out.println("Recursive call stack space: O(log n)");

        scanner.close();
    }
}
