import java.util.Scanner;
import java.util.Arrays;

public class SecondLargestElement {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Find the Second-Largest Distinct Element ===");
        System.out.print("Enter the number of elements: ");
        int size = scanner.nextInt();

        if (size < 2) {
            System.out.println("Please enter at least two elements.");
            scanner.close();
            return;
        }

        int[] numbers = new int[size];

        System.out.println("Enter " + size + " integer elements:");
        for (int i = 0; i < size; i++) {
            System.out.print("Element " + (i + 1) + ": ");
            numbers[i] = scanner.nextInt();
        }

        int largest = Integer.MIN_VALUE;
        int secondLargest = Integer.MIN_VALUE;
        boolean hasLargest = false;
        boolean hasSecondLargest = false;

        for (int number : numbers) {
            if (!hasLargest || number > largest) {
                if (hasLargest) {
                    secondLargest = largest;
                    hasSecondLargest = true;
                }
                largest = number;
                hasLargest = true;
            } else if (number < largest
                    && (!hasSecondLargest || number > secondLargest)) {
                secondLargest = number;
                hasSecondLargest = true;
            }
        }

        System.out.println("\nArray elements: " + Arrays.toString(numbers));
        System.out.println("Largest element: " + largest);

        if (hasSecondLargest) {
            System.out.println("Second-largest distinct element: " + secondLargest);
        } else {
            System.out.println("No second-largest distinct element exists.");
        }

        scanner.close();
    }
}
