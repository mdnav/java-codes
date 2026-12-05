import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

public class LambdaExpressionDemo {

    @FunctionalInterface
    interface Calculator {
        int calculate(int first, int second);
    }

    public static void main(String[] args) {
        System.out.println("=== Java Lambda Expression Demo ===");

        // A lambda provides the implementation of a functional interface.
        Calculator addition = (first, second) -> first + second;
        Calculator multiplication = (first, second) -> first * second;

        System.out.println("\n--- Custom Functional Interface ---");
        System.out.println("Addition: " + addition.calculate(10, 5));
        System.out.println("Multiplication: " + multiplication.calculate(10, 5));

        List<Integer> numbers = Arrays.asList(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);

        // Predicate tests each number and returns true or false.
        Predicate<Integer> isEven = number -> number % 2 == 0;

        // Consumer performs an action on each accepted number.
        Consumer<Integer> printNumber = number ->
                System.out.println("Even number: " + number);

        System.out.println("\n--- Predicate and Consumer ---");
        for (int number : numbers) {
            if (isEven.test(number)) {
                printNumber.accept(number);
            }
        }

        // Function transforms an input value into an output value.
        Function<Integer, Integer> square = number -> number * number;

        System.out.println("\n--- Function ---");
        for (int number : numbers) {
            System.out.println(number + " squared = " + square.apply(number));
        }

        // Lambda expressions can also be used directly with collection operations.
        System.out.println("\n--- forEach with Lambda ---");
        numbers.forEach(number -> System.out.print(number + " "));
        System.out.println();

        System.out.println("\nLambda expression demonstration completed.");
    }
}
