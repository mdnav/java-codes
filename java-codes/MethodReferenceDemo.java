import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

public class MethodReferenceDemo {

    // A static method used in the static method reference example.
    static void printMessage(String message) {
        System.out.println(message);
    }

    // An instance method used in the instance method reference example.
    void displayName(String name) {
        System.out.println("Hello, " + name + "!");
    }

    // A constructor used in the constructor reference example.
    static class Student {
        private final String name;

        Student(String name) {
            this.name = name;
        }

        void introduce() {
            System.out.println("I am " + name + ".");
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Java Method Reference Demo ===");

        // 1. Static method reference: ClassName::staticMethod
        System.out.println("\n--- Static Method Reference ---");
        List<String> messages = Arrays.asList(
                "Learning Java",
                "Practicing method references",
                "Building projects"
        );
        messages.forEach(MethodReferenceDemo::printMessage);

        // 2. Instance method reference: object::instanceMethod
        System.out.println("\n--- Instance Method Reference ---");
        MethodReferenceDemo demo = new MethodReferenceDemo();
        List<String> names = Arrays.asList("Naveed", "Aisha", "Rahul");
        names.forEach(demo::displayName);

        // 3. Method reference to an instance method of an arbitrary object.
        System.out.println("\n--- Arbitrary Object Method Reference ---");
        Function<String, String> toUpperCase = String::toUpperCase;
        System.out.println(toUpperCase.apply("java programming"));

        // 4. Constructor reference: ClassName::new
        System.out.println("\n--- Constructor Reference ---");
        Function<String, Student> studentCreator = Student::new;
        Student student = studentCreator.apply("Naveed");
        student.introduce();

        // A Supplier can also use a constructor reference with no arguments.
        Supplier<StringBuilder> builderCreator = StringBuilder::new;
        StringBuilder builder = builderCreator.get();
        builder.append("Method references are concise.");
        System.out.println(builder);

        System.out.println("\nMethod reference demonstration completed.");
    }
}
