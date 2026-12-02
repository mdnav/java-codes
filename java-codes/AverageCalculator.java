import java.util.Scanner;

public class AverageCalculator {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.print("How many numbers will you enter? ");
        int count = scanner.nextInt();

        if (count <= 0) {
            System.out.println("Please enter a count greater than zero.");
            scanner.close();
            return;
        }

        double sum = 0.0;
        double minimum = Double.POSITIVE_INFINITY;
        double maximum = Double.NEGATIVE_INFINITY;

        for (int i = 1; i <= count; i++) {
            System.out.print("Enter number " + i + ": ");
            double number = scanner.nextDouble();

            if (!Double.isFinite(number)) {
                System.out.println("Please enter a finite number.");
                scanner.close();
                return;
            }

            sum += number;

            if (number < minimum) {
                minimum = number;
            }

            if (number > maximum) {
                maximum = number;
            }
        }

        double average = sum / count;

        System.out.println("\n--- Calculation Results ---");
        System.out.println("Count   : " + count);
        System.out.printf("Sum     : %.2f%n", sum);
        System.out.printf("Average : %.2f%n", average);
        System.out.printf("Minimum : %.2f%n", minimum);
        System.out.printf("Maximum : %.2f%n", maximum);

        scanner.close();
    }
}
