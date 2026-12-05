import java.util.ArrayList;
import java.util.Scanner;

public class ToDoListConsole {

    private static class Task {
        private final int id;
        private String description;
        private boolean completed;

        Task(int id, String description) {
            this.id = id;
            this.description = description;
            this.completed = false;
        }

        int getId() {
            return id;
        }

        boolean isCompleted() {
            return completed;
        }

        boolean matches(String query) {
            return description.toLowerCase().contains(query.toLowerCase());
        }

        void markCompleted() {
            completed = true;
        }

        void display() {
            String status = completed ? "Completed" : "Pending";
            System.out.printf("[%s] ID: %d | %s%n", status, id, description);
        }
    }

    private final ArrayList<Task> tasks = new ArrayList<>();
    private int nextId = 1;

    private Task findTaskById(int id) {
        for (Task task : tasks) {
            if (task.getId() == id) {
                return task;
            }
        }
        return null;
    }

    private void addTask(Scanner scanner) {
        System.out.print("Enter task description: ");
        String description = scanner.nextLine().trim();

        if (description.isEmpty()) {
            System.out.println("Task description cannot be empty.");
            return;
        }

        tasks.add(new Task(nextId++, description));
        System.out.println("Task added successfully.");
    }

    private void displayTasks(String filter) {
        if (tasks.isEmpty()) {
            System.out.println("Your to-do list is empty.");
            return;
        }

        System.out.println("\n--- " + filter + " Tasks ---");
        boolean found = false;

        for (Task task : tasks) {
            if (filter.equals("All")
                    || (filter.equals("Pending") && !task.isCompleted())
                    || (filter.equals("Completed") && task.isCompleted())) {
                task.display();
                found = true;
            }
        }

        if (!found) {
            System.out.println("No " + filter.toLowerCase() + " tasks found.");
        }
    }

    private void completeTask(Scanner scanner) {
        System.out.print("Enter task ID to mark as completed: ");
        int id = readInteger(scanner);

        if (id == Integer.MIN_VALUE) {
            return;
        }

        Task task = findTaskById(id);
        if (task == null) {
            System.out.println("Task not found.");
        } else if (task.isCompleted()) {
            System.out.println("This task is already completed.");
        } else {
            task.markCompleted();
            System.out.println("Task marked as completed.");
        }
    }

    private void deleteTask(Scanner scanner) {
        System.out.print("Enter task ID to delete: ");
        int id = readInteger(scanner);

        if (id == Integer.MIN_VALUE) {
            return;
        }

        Task task = findTaskById(id);
        if (task == null) {
            System.out.println("Task not found.");
        } else {
            tasks.remove(task);
            System.out.println("Task deleted successfully.");
        }
    }

    private void searchTasks(Scanner scanner) {
        System.out.print("Enter text to search: ");
        String query = scanner.nextLine().trim();

        if (query.isEmpty()) {
            System.out.println("Search text cannot be empty.");
            return;
        }

        boolean found = false;
        System.out.println("\n--- Search Results ---");

        for (Task task : tasks) {
            if (task.matches(query)) {
                task.display();
                found = true;
            }
        }

        if (!found) {
            System.out.println("No matching tasks found.");
        }
    }

    private void displaySummary() {
        int completed = 0;

        for (Task task : tasks) {
            if (task.isCompleted()) {
                completed++;
            }
        }

        int pending = tasks.size() - completed;
        System.out.println("\n--- Task Summary ---");
        System.out.println("Total tasks: " + tasks.size());
        System.out.println("Completed: " + completed);
        System.out.println("Pending: " + pending);
    }

    private static int readInteger(Scanner scanner) {
        String input = scanner.nextLine().trim();

        try {
            return Integer.parseInt(input);
        } catch (NumberFormatException exception) {
            System.out.println("Please enter a valid integer ID.");
            return Integer.MIN_VALUE;
        }
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);
        ToDoListConsole todo = new ToDoListConsole();
        boolean running = true;

        System.out.println("=== Console To-Do List Application ===");

        while (running) {
            System.out.println("\n1. Add Task");
            System.out.println("2. Display All Tasks");
            System.out.println("3. Display Pending Tasks");
            System.out.println("4. Display Completed Tasks");
            System.out.println("5. Mark Task as Completed");
            System.out.println("6. Delete Task");
            System.out.println("7. Search Tasks");
            System.out.println("8. Task Summary");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            String choice = scanner.nextLine().trim();

            switch (choice) {
                case "1":
                    todo.addTask(scanner);
                    break;
                case "2":
                    todo.displayTasks("All");
                    break;
                case "3":
                    todo.displayTasks("Pending");
                    break;
                case "4":
                    todo.displayTasks("Completed");
                    break;
                case "5":
                    todo.completeTask(scanner);
                    break;
                case "6":
                    todo.deleteTask(scanner);
                    break;
                case "7":
                    todo.searchTasks(scanner);
                    break;
                case "8":
                    todo.displaySummary();
                    break;
                case "0":
                    running = false;
                    System.out.println("Thank you for using the To-Do List. Goodbye!");
                    break;
                default:
                    System.out.println("Invalid option. Choose from 0 to 8.");
            }
        }

        scanner.close();
    }
}
