import java.util.Optional;

public class OptionalDemo {

    public static void main(String[] args) {
        System.out.println("=== Java Optional Demo ===");

        // of() creates an Optional containing a non-null value.
        Optional<String> presentValue = Optional.of("Java Programming");
        System.out.println("\nValue created with of(): " + presentValue.get());

        // ofNullable() safely handles a value that may be null.
        String possibleName = null;
        Optional<String> optionalName = Optional.ofNullable(possibleName);
        System.out.println("Optional created with ofNullable(): " + optionalName);

        // isPresent() checks whether a value exists.
        System.out.println("\nIs presentValue available? " + presentValue.isPresent());
        System.out.println("Is optionalName available? " + optionalName.isPresent());

        // ifPresent() runs an action only when a value exists.
        System.out.println("\n--- ifPresent() ---");
        presentValue.ifPresent(value -> System.out.println("Stored value: " + value));
        optionalName.ifPresent(value -> System.out.println("Name: " + value));

        // orElse() supplies a default value when the Optional is empty.
        String name = optionalName.orElse("Guest");
        System.out.println("\nName using orElse(): " + name);

        // orElseGet() obtains a fallback value from a Supplier.
        String city = Optional.<String>empty()
                .orElseGet(() -> "City not provided");
        System.out.println("City using orElseGet(): " + city);

        // map() transforms a value only when it is present.
        Optional<Integer> nameLength = presentValue.map(String::length);
        System.out.println("\nLength of stored text: " + nameLength.orElse(0));

        // filter() keeps the value only when it matches a condition.
        Optional<String> filteredValue = presentValue
                .filter(value -> value.startsWith("Java"));
        System.out.println("Value after filter(): " + filteredValue.orElse("No match"));

        // orElseThrow() throws an exception if no value is available.
        try {
            String requiredValue = Optional.<String>empty()
                    .orElseThrow(() -> new IllegalStateException("Required value is missing"));
            System.out.println(requiredValue);
        } catch (IllegalStateException exception) {
            System.out.println("\nException handled: " + exception.getMessage());
        }

        System.out.println("\nOptional demonstration completed.");
    }
}
