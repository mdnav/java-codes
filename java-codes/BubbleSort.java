import java.util.Scanner;
import java.util.Arrays;

public class BubbleSort {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Bubble Sort ===");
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

        // Bubble sort: move the largest remaining element to the end each pass.
        for (int i = 0; i < size - 1; i++) {
            boolean swapped = false;

            for (int j = 0; j < size - 1 - i; j++) {
                if (numbers[j] > numbers[j + 1]) {
                    int temp = numbers[j];
                    numbers[j] = numbers[j + 1];
                    numbers[j + 1] = temp;
                    swapped = true;
                }
            }

            System.out.println("After pass " + (i + 1) + ": "
                    + Arrays.toString(numbers));

            // If no elements were swapped, the array is already sorted.
            if (!swapped) {
                System.out.println("Array is already sorted; stopping early.");
                break;
            }
        }

        System.out.println("\nSorted array (ascending): "
                + Arrays.toString(numbers));

        scanner.close();
    }
}
