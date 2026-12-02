import java.util.Scanner;

public class RecursionPower {

    // Calculates base raised to a non-negative integer exponent recursively.
    public static double power(double base, int exponent) {
        if (exponent == 0) {
            return 1.0;
        }

        return base * power(base, exponent - 1);
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Power Calculation Using Recursion ===");
        System.out.print("Enter the base: ");
        double base = scanner.nextDouble();

        System.out.print("Enter the exponent (integer): ");
        int exponent = scanner.nextInt();

        if (!Double.isFinite(base)) {
            System.out.println("Please enter a finite base value.");
            scanner.close();
            return;
        }

        if (base == 0.0 && exponent < 0) {
            System.out.println("Error: Zero cannot be raised to a negative exponent.");
            scanner.close();
            return;
        }

        // Convert to long before negation to safely handle Integer.MIN_VALUE.
        long positiveExponent = exponent < 0 ? -(long) exponent : exponent;
        double result = power(base, (int) positiveExponent);

        if (exponent < 0) {
            result = 1.0 / result;
        }

        System.out.printf("%.4f raised to the power %d = %.10g%n",
                base, exponent, result);

        scanner.close();
    }
}
