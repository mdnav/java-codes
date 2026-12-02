import java.util.Scanner;

public class CalculatorMethods {

    public static double add(double first, double second) {
        return first + second;
    }

    public static double subtract(double first, double second) {
        return first - second;
    }

    public static double multiply(double first, double second) {
        return first * second;
    }

    public static double divide(double first, double second) {
        if (second == 0) {
            throw new ArithmeticException("Division by zero is not allowed.");
        }
        return first / second;
    }

    public static double modulus(double first, double second) {
        if (second == 0) {
            throw new ArithmeticException("Modulus by zero is not allowed.");
        }
        return first % second;
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Java Calculator Using Methods ===");
        System.out.print("Enter the first number: ");
        double first = scanner.nextDouble();

        System.out.print("Enter the second number: ");
        double second = scanner.nextDouble();

        System.out.println("\nChoose an operation:");
        System.out.println("1. Addition (+)");
        System.out.println("2. Subtraction (-)");
        System.out.println("3. Multiplication (*)");
        System.out.println("4. Division (/)");
        System.out.println("5. Modulus (%)");
        System.out.print("Enter your choice (1-5): ");
        int choice = scanner.nextInt();

        double result;

        switch (choice) {
            case 1:
                result = add(first, second);
                break;
            case 2:
                result = subtract(first, second);
                break;
            case 3:
                result = multiply(first, second);
                break;
            case 4:
                if (second == 0) {
                    System.out.println("Error: Division by zero is not allowed.");
                    scanner.close();
                    return;
                }
                result = divide(first, second);
                break;
            case 5:
                if (second == 0) {
                    System.out.println("Error: Modulus by zero is not allowed.");
                    scanner.close();
                    return;
                }
                result = modulus(first, second);
                break;
            default:
                System.out.println("Invalid choice. Please select a number from 1 to 5.");
                scanner.close();
                return;
        }

        System.out.printf("Result: %.2f%n", result);
        scanner.close();
    }
}
