import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public class ComparableComparatorDemo {

    // Comparable defines the natural ordering of Student objects.
    static class Student implements Comparable<Student> {
        private final int id;
        private final String name;
        private final int age;
        private final double marks;

        Student(int id, String name, int age, double marks) {
            this.id = id;
            this.name = name;
            this.age = age;
            this.marks = marks;
        }

        @Override
        public int compareTo(Student other) {
            // Natural order: sort students by ID.
            return Integer.compare(this.id, other.id);
        }

        @Override
        public String toString() {
            return "ID: " + id + ", Name: " + name
                    + ", Age: " + age + ", Marks: " + marks;
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Comparable and Comparator Demo ===");

        List<Student> students = new ArrayList<>(Arrays.asList(
                new Student(103, "Rahul", 21, 85.5),
                new Student(101, "Naveed", 20, 92.0),
                new Student(104, "Aisha", 22, 88.5),
                new Student(102, "Sara", 20, 92.0)
        ));

        // 1. Comparable: uses the class's natural ordering.
        System.out.println("\n--- Comparable: Sort by ID ---");
        Collections.sort(students);
        students.forEach(System.out::println);

        // 2. Comparator: custom ordering by name.
        System.out.println("\n--- Comparator: Sort by Name ---");
        students.sort(Comparator.comparing(student -> student.name));
        students.forEach(System.out::println);

        // 3. Custom ordering by age, then by name.
        System.out.println("\n--- Comparator: Sort by Age, Then Name ---");
        students.sort(
                Comparator.comparingInt((Student student) -> student.age)
                        .thenComparing(student -> student.name)
        );
        students.forEach(System.out::println);

        // 4. Sort by marks in descending order.
        System.out.println("\n--- Comparator: Sort by Marks (Descending) ---");
        students.sort(
                Comparator.comparingDouble((Student student) -> student.marks)
                        .reversed()
        );
        students.forEach(System.out::println);

        // 5. Reverse the natural order (ID descending).
        System.out.println("\n--- Reverse Natural Order: ID Descending ---");
        students.sort(Comparator.reverseOrder());
        students.forEach(System.out::println);

        System.out.println("\nSorting demonstration completed.");
    }
}
