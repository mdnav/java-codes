import java.util.Scanner;

public class ArrayMaxMin {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Find Maximum and Minimum in an Array ===");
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

        int minimum = numbers[0];
        int maximum = numbers[0];

        for (int i = 1; i < size; i++) {
            if (numbers[i] < minimum) {
                minimum = numbers[i];
            }

            if (numbers[i] > maximum) {
                maximum = numbers[i];
            }
        }

        System.out.print("\nArray elements: ");
        for (int number : numbers) {
            System.out.print(number + " ");
        }

        System.out.println("\nMinimum element: " + minimum);
        System.out.println("Maximum element: " + maximum);

        scanner.close();
    }
}
