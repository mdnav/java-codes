import java.util.Scanner;

public class QueueImplementation {
    private final int[] queue;
    private int front;
    private int rear;
    private int size;

    public QueueImplementation(int capacity) {
        queue = new int[capacity];
        front = 0;
        rear = -1;
        size = 0;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public boolean isFull() {
        return size == queue.length;
    }

    // Circular queue: reuse positions freed by dequeue operations.
    public void enqueue(int value) {
        if (isFull()) {
            System.out.println("Queue Overflow: cannot enqueue; the queue is full.");
            return;
        }

        rear = (rear + 1) % queue.length;
        queue[rear] = value;
        size++;
        System.out.println(value + " added to the queue.");
    }

    public void dequeue() {
        if (isEmpty()) {
            System.out.println("Queue Underflow: cannot dequeue; the queue is empty.");
            return;
        }

        int removed = queue[front];
        front = (front + 1) % queue.length;
        size--;

        if (size == 0) {
            front = 0;
            rear = -1;
        }

        System.out.println("Removed element: " + removed);
    }

    public void peek() {
        if (isEmpty()) {
            System.out.println("The queue is empty. Nothing to peek.");
            return;
        }

        System.out.println("Front element: " + queue[front]);
    }

    public void display() {
        if (isEmpty()) {
            System.out.println("The queue is empty.");
            return;
        }

        System.out.println("Queue elements (front to rear):");
        for (int i = 0; i < size; i++) {
            int index = (front + i) % queue.length;
            System.out.print(queue[index]);
            if (i < size - 1) {
                System.out.print(" <- ");
            }
        }
        System.out.println();
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Queue Implementation Using Circular Array ===");
        System.out.print("Enter queue capacity: ");
        int capacity = scanner.nextInt();

        if (capacity <= 0) {
            System.out.println("Queue capacity must be greater than zero.");
            scanner.close();
            return;
        }

        QueueImplementation queue = new QueueImplementation(capacity);
        boolean running = true;

        while (running) {
            System.out.println("\n--- Queue Menu (FIFO) ---");
            System.out.println("1. Enqueue");
            System.out.println("2. Dequeue");
            System.out.println("3. Peek (Front)");
            System.out.println("4. Display");
            System.out.println("5. Check if Empty");
            System.out.println("6. Check if Full");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            int choice = scanner.nextInt();

            switch (choice) {
                case 1:
                    System.out.print("Enter value to enqueue: ");
                    queue.enqueue(scanner.nextInt());
                    break;
                case 2:
                    queue.dequeue();
                    break;
                case 3:
                    queue.peek();
                    break;
                case 4:
                    queue.display();
                    break;
                case 5:
                    System.out.println(queue.isEmpty()
                            ? "The queue is empty."
                            : "The queue is not empty.");
                    break;
                case 6:
                    System.out.println(queue.isFull()
                            ? "The queue is full."
                            : "The queue is not full.");
                    break;
                case 0:
                    running = false;
                    System.out.println("Exiting queue program.");
                    break;
                default:
                    System.out.println("Invalid option. Choose from 0 to 6.");
            }
        }

        scanner.close();
    }
}
