public class GenericsDemo {

    // A generic class can work with different reference types.
    static class Box<T> {
        private T value;

        public void setValue(T value) {
            this.value = value;
        }

        public T getValue() {
            return value;
        }
    }

    // A generic class with two type parameters.
    static class Pair<K, V> {
        private final K key;
        private final V value;

        Pair(K key, V value) {
            this.key = key;
            this.value = value;
        }

        public void display() {
            System.out.println("Key: " + key + ", Value: " + value);
        }
    }

    // A generic method declares its own type parameter.
    public static <T> void printArray(T[] array) {
        for (T item : array) {
            System.out.print(item + " ");
        }
        System.out.println();
    }

    // A bounded type parameter restricts T to Number or its subclasses.
    public static <T extends Number> double calculateDouble(T number) {
        return number.doubleValue() * 2;
    }

    // A generic interface.
    interface Container<T> {
        void add(T item);

        T get();
    }

    static class StringContainer implements Container<String> {
        private String item;

        @Override
        public void add(String item) {
            this.item = item;
        }

        @Override
        public String get() {
            return item;
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Java Generics Demo ===");

        // 1. Generic class with different data types.
        System.out.println("\n--- Generic Class ---");
        Box<String> stringBox = new Box<>();
        stringBox.setValue("Hello, Generics!");
        System.out.println("String box: " + stringBox.getValue());

        Box<Integer> integerBox = new Box<>();
        integerBox.setValue(100);
        System.out.println("Integer box: " + integerBox.getValue());

        // 2. Generic class with two type parameters.
        System.out.println("\n--- Multiple Type Parameters ---");
        Pair<Integer, String> student = new Pair<>(101, "Naveed");
        student.display();

        // 3. Generic method with different array types.
        System.out.println("\n--- Generic Method ---");
        Integer[] numbers = {10, 20, 30};
        String[] names = {"Java", "Python", "C++"};

        System.out.print("Numbers: ");
        printArray(numbers);

        System.out.print("Languages: ");
        printArray(names);

        // 4. Bounded type parameter.
        System.out.println("\n--- Bounded Type Parameter ---");
        System.out.println("Double of integer 25: " + calculateDouble(25));
        System.out.println("Double of decimal 4.5: " + calculateDouble(4.5));

        // 5. Generic interface implementation.
        System.out.println("\n--- Generic Interface ---");
        StringContainer container = new StringContainer();
        container.add("Generics improve type safety.");
        System.out.println("Stored item: " + container.get());

        System.out.println("\nGenerics demonstration completed.");
    }
}
