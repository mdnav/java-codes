import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

public class StreamAPIDemo {

    public static void main(String[] args) {
        System.out.println("=== Java Stream API Demo ===");

        List<Integer> numbers = Arrays.asList(5, 2, 8, 2, 9, 1, 6, 5, 4);

        System.out.println("\nOriginal numbers: " + numbers);

        // filter() keeps only elements that match a condition.
        List<Integer> evenNumbers = numbers.stream()
                .filter(number -> number % 2 == 0)
                .collect(Collectors.toList());
        System.out.println("\nEven numbers: " + evenNumbers);

        // map() transforms each element.
        List<Integer> squares = numbers.stream()
                .map(number -> number * number)
                .collect(Collectors.toList());
        System.out.println("Squares: " + squares);

        // distinct() removes duplicate elements.
        List<Integer> uniqueNumbers = numbers.stream()
                .distinct()
                .collect(Collectors.toList());
        System.out.println("Unique numbers: " + uniqueNumbers);

        // sorted() arranges elements in natural order.
        List<Integer> sortedNumbers = numbers.stream()
                .distinct()
                .sorted()
                .collect(Collectors.toList());
        System.out.println("Sorted unique numbers: " + sortedNumbers);

        // reduce() combines elements into a single result.
        int sum = numbers.stream()
                .reduce(0, Integer::sum);
        System.out.println("Sum of all numbers: " + sum);

        // count() returns the number of matching elements.
        long numbersGreaterThanFive = numbers.stream()
                .filter(number -> number > 5)
                .count();
        System.out.println("Numbers greater than 5: " + numbersGreaterThanFive);

        // Stream operations can be chained together.
        List<Integer> processedNumbers = numbers.stream()
                .filter(number -> number % 2 == 0)
                .map(number -> number * 10)
                .sorted()
                .collect(Collectors.toList());
        System.out.println("Even numbers multiplied by 10 and sorted: "
                + processedNumbers);

        // Streams can also process strings.
        List<String> names = Arrays.asList("Naveed", "Aisha", "Rahul", "Sara");
        List<String> longNames = names.stream()
                .filter(name -> name.length() > 4)
                .map(String::toUpperCase)
                .collect(Collectors.toList());

        System.out.println("\nNames longer than 4 characters (uppercase): "
                + longNames);

        System.out.println("\nStream API demonstration completed.");
    }
}
