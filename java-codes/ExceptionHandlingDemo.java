import java.util.InputMismatchException;
import java.util.Scanner;

public class ExceptionHandlingDemo {

    // Custom exception for values that are outside the allowed range.
    private static class InvalidAgeException extends Exception {
        InvalidAgeException(String message) {
            super(message);
        }
    }

    // Demonstrates a method that declares a checked exception with throws.
    public static void validateAge(int age) throws InvalidAgeException {
        if (age < 0 || age > 120) {
            throw new InvalidAgeException("Age must be between 0 and 120.");
        }

        if (age < 18) {
            throw new InvalidAgeException("You must be at least 18 years old.");
        }

        System.out.println("Age validation successful. You are eligible.");
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Java Exception Handling Demo ===");

        try {
            System.out.print("Enter an integer numerator: ");
            int numerator = scanner.nextInt();

            System.out.print("Enter an integer denominator: ");
            int denominator = scanner.nextInt();

            int result = numerator / denominator;
            System.out.println("Division result: " + result);

            System.out.print("\nEnter your age: ");
            int age = scanner.nextInt();

            validateAge(age);

        } catch (ArithmeticException exception) {
            System.out.println("Arithmetic error: " + exception.getMessage());
            System.out.println("The denominator must not be zero.");

        } catch (InputMismatchException exception) {
            System.out.println("Input error: Please enter valid integers.");

        } catch (InvalidAgeException exception) {
            System.out.println("Age validation error: " + exception.getMessage());

        } finally {
            System.out.println("\nFinally block executed.");
            scanner.close();
            System.out.println("Scanner closed. Program finished.");
        }
    }
}
