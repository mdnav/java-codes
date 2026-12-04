import java.util.ArrayList;
import java.util.Scanner;

public class StudentManagement {

    private static class Student {
        private final int id;
        private String name;
        private double marks;

        Student(int id, String name, double marks) {
            this.id = id;
            this.name = name;
            this.marks = marks;
        }

        int getId() {
            return id;
        }

        void update(String name, double marks) {
            this.name = name;
            this.marks = marks;
        }

        void display() {
            System.out.printf("ID: %d | Name: %s | Marks: %.2f%n",
                    id, name, marks);
        }
    }

    private final ArrayList<Student> students = new ArrayList<>();

    private Student findStudent(int id) {
        for (Student student : students) {
            if (student.getId() == id) {
                return student;
            }
        }
        return null;
    }

    private void addStudent(Scanner scanner) {
        System.out.print("Enter student ID: ");
        int id = scanner.nextInt();
        scanner.nextLine();

        if (findStudent(id) != null) {
            System.out.println("A student with this ID already exists.");
            return;
        }

        System.out.print("Enter student name: ");
        String name = scanner.nextLine().trim();

        if (name.isEmpty()) {
            System.out.println("Student name cannot be empty.");
            return;
        }

        System.out.print("Enter marks (0-100): ");
        double marks = scanner.nextDouble();

        if (!Double.isFinite(marks) || marks < 0 || marks > 100) {
            System.out.println("Marks must be a finite value between 0 and 100.");
            return;
        }

        students.add(new Student(id, name, marks));
        System.out.println("Student added successfully.");
    }

    private void displayStudents() {
        if (students.isEmpty()) {
            System.out.println("No student records available.");
            return;
        }

        System.out.println("\n--- Student Records ---");
        for (Student student : students) {
            student.display();
        }
    }

    private void searchStudent(Scanner scanner) {
        System.out.print("Enter student ID to search: ");
        int id = scanner.nextInt();

        Student student = findStudent(id);
        if (student == null) {
            System.out.println("Student not found.");
        } else {
            System.out.println("Student found:");
            student.display();
        }
    }

    private void updateStudent(Scanner scanner) {
        System.out.print("Enter student ID to update: ");
        int id = scanner.nextInt();
        scanner.nextLine();

        Student student = findStudent(id);
        if (student == null) {
            System.out.println("Student not found.");
            return;
        }

        System.out.print("Enter new name: ");
        String name = scanner.nextLine().trim();

        if (name.isEmpty()) {
            System.out.println("Student name cannot be empty.");
            return;
        }

        System.out.print("Enter new marks (0-100): ");
        double marks = scanner.nextDouble();

        if (!Double.isFinite(marks) || marks < 0 || marks > 100) {
            System.out.println("Marks must be a finite value between 0 and 100.");
            return;
        }

        student.update(name, marks);
        System.out.println("Student record updated successfully.");
    }

    private void deleteStudent(Scanner scanner) {
        System.out.print("Enter student ID to delete: ");
        int id = scanner.nextInt();

        Student student = findStudent(id);
        if (student == null) {
            System.out.println("Student not found.");
            return;
        }

        students.remove(student);
        System.out.println("Student record deleted successfully.");
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);
        StudentManagement manager = new StudentManagement();
        boolean running = true;

        System.out.println("=== Student Management System ===");

        while (running) {
            System.out.println("\n1. Add Student");
            System.out.println("2. Display All Students");
            System.out.println("3. Search Student by ID");
            System.out.println("4. Update Student");
            System.out.println("5. Delete Student");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            int choice = scanner.nextInt();

            switch (choice) {
                case 1:
                    manager.addStudent(scanner);
                    break;
                case 2:
                    manager.displayStudents();
                    break;
                case 3:
                    manager.searchStudent(scanner);
                    break;
                case 4:
                    manager.updateStudent(scanner);
                    break;
                case 5:
                    manager.deleteStudent(scanner);
                    break;
                case 0:
                    running = false;
                    System.out.println("Exiting Student Management System.");
                    break;
                default:
                    System.out.println("Invalid option. Choose from 0 to 5.");
            }
        }

        scanner.close();
    }
}
