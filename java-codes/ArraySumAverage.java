import java.util.Scanner;

public class ArraySumAverage {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Sum and Average of Array Elements ===");
        System.out.print("Enter the number of elements: ");
        int size = scanner.nextInt();

        if (size <= 0) {
            System.out.println("Array size must be greater than zero.");
            scanner.close();
            return;
        }

        int[] numbers = new int[size];
        long sum = 0;

        System.out.println("Enter " + size + " integer elements:");
        for (int i = 0; i < size; i++) {
            System.out.print("Element " + (i + 1) + ": ");
            numbers[i] = scanner.nextInt();
            sum += numbers[i];
        }

        double average = (double) sum / size;

        System.out.print("\nArray elements: ");
        for (int number : numbers) {
            System.out.print(number + " ");
        }

        System.out.println("\nNumber of elements: " + size);
        System.out.println("Sum: " + sum);
        System.out.printf("Average: %.2f%n", average);

        scanner.close();
    }
}
