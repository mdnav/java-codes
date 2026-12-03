import java.util.Scanner;

public class StackImplementation {
    private final int[] stack;
    private int top;

    public StackImplementation(int capacity) {
        stack = new int[capacity];
        top = -1;
    }

    public boolean isEmpty() {
        return top == -1;
    }

    public boolean isFull() {
        return top == stack.length - 1;
    }

    public void push(int value) {
        if (isFull()) {
            System.out.println("Stack Overflow: cannot push; the stack is full.");
            return;
        }

        stack[++top] = value;
        System.out.println(value + " pushed onto the stack.");
    }

    public void pop() {
        if (isEmpty()) {
            System.out.println("Stack Underflow: cannot pop; the stack is empty.");
            return;
        }

        System.out.println("Popped element: " + stack[top--]);
    }

    public void peek() {
        if (isEmpty()) {
            System.out.println("The stack is empty. Nothing to peek.");
            return;
        }

        System.out.println("Top element: " + stack[top]);
    }

    public void display() {
        if (isEmpty()) {
            System.out.println("The stack is empty.");
            return;
        }

        System.out.println("Stack elements (top to bottom):");
        for (int i = top; i >= 0; i--) {
            System.out.println("| " + stack[i] + " |");
        }
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Stack Implementation Using Array ===");
        System.out.print("Enter stack capacity: ");
        int capacity = scanner.nextInt();

        if (capacity <= 0) {
            System.out.println("Stack capacity must be greater than zero.");
            scanner.close();
            return;
        }

        StackImplementation stack = new StackImplementation(capacity);
        boolean running = true;

        while (running) {
            System.out.println("\n--- Stack Menu (LIFO) ---");
            System.out.println("1. Push");
            System.out.println("2. Pop");
            System.out.println("3. Peek");
            System.out.println("4. Display");
            System.out.println("5. Check if Empty");
            System.out.println("6. Check if Full");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            int choice = scanner.nextInt();

            switch (choice) {
                case 1:
                    System.out.print("Enter value to push: ");
                    stack.push(scanner.nextInt());
                    break;
                case 2:
                    stack.pop();
                    break;
                case 3:
                    stack.peek();
                    break;
                case 4:
                    stack.display();
                    break;
                case 5:
                    System.out.println(stack.isEmpty()
                            ? "The stack is empty."
                            : "The stack is not empty.");
                    break;
                case 6:
                    System.out.println(stack.isFull()
                            ? "The stack is full."
                            : "The stack is not full.");
                    break;
                case 0:
                    running = false;
                    System.out.println("Exiting stack program.");
                    break;
                default:
                    System.out.println("Invalid option. Choose from 0 to 6.");
            }
        }

        scanner.close();
    }
}
