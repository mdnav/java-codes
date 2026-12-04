import java.util.Scanner;

public class LinkedListBasics {

    // A node stores data and a reference to the next node.
    private static class Node {
        int data;
        Node next;

        Node(int data) {
            this.data = data;
            this.next = null;
        }
    }

    private Node head;

    // Insert a new node at the beginning.
    public void insertAtBeginning(int value) {
        Node newNode = new Node(value);
        newNode.next = head;
        head = newNode;
        System.out.println(value + " inserted at the beginning.");
    }

    // Insert a new node at the end.
    public void insertAtEnd(int value) {
        Node newNode = new Node(value);

        if (head == null) {
            head = newNode;
        } else {
            Node current = head;
            while (current.next != null) {
                current = current.next;
            }
            current.next = newNode;
        }

        System.out.println(value + " inserted at the end.");
    }

    // Delete the first node containing the given value.
    public void deleteValue(int value) {
        if (head == null) {
            System.out.println("The linked list is empty.");
            return;
        }

        if (head.data == value) {
            head = head.next;
            System.out.println(value + " deleted from the linked list.");
            return;
        }

        Node current = head;
        while (current.next != null && current.next.data != value) {
            current = current.next;
        }

        if (current.next == null) {
            System.out.println(value + " was not found. Nothing was deleted.");
        } else {
            current.next = current.next.next;
            System.out.println(value + " deleted from the linked list.");
        }
    }

    // Search for a value and return its zero-based position.
    public int search(int value) {
        Node current = head;
        int index = 0;

        while (current != null) {
            if (current.data == value) {
                return index;
            }
            current = current.next;
            index++;
        }

        return -1;
    }

    // Traverse and display all nodes.
    public void display() {
        if (head == null) {
            System.out.println("The linked list is empty.");
            return;
        }

        Node current = head;
        System.out.print("Linked list: ");
        while (current != null) {
            System.out.print(current.data + " -> ");
            current = current.next;
        }
        System.out.println("null");
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);
        LinkedListBasics list = new LinkedListBasics();
        boolean running = true;

        System.out.println("=== Singly Linked List Implementation ===");

        while (running) {
            System.out.println("\n--- Linked List Menu ---");
            System.out.println("1. Insert at beginning");
            System.out.println("2. Insert at end");
            System.out.println("3. Delete by value");
            System.out.println("4. Search for a value");
            System.out.println("5. Display list");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            int choice = scanner.nextInt();

            switch (choice) {
                case 1:
                    System.out.print("Enter value: ");
                    list.insertAtBeginning(scanner.nextInt());
                    break;
                case 2:
                    System.out.print("Enter value: ");
                    list.insertAtEnd(scanner.nextInt());
                    break;
                case 3:
                    System.out.print("Enter value to delete: ");
                    list.deleteValue(scanner.nextInt());
                    break;
                case 4:
                    System.out.print("Enter value to search: ");
                    int target = scanner.nextInt();
                    int position = list.search(target);
                    if (position == -1) {
                        System.out.println(target + " was not found.");
                    } else {
                        System.out.println(target + " found at position " + position + ".");
                    }
                    break;
                case 5:
                    list.display();
                    break;
                case 0:
                    running = false;
                    System.out.println("Exiting linked list program.");
                    break;
                default:
                    System.out.println("Invalid option. Choose from 0 to 5.");
            }
        }

        scanner.close();
    }
}
