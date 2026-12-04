import java.util.ArrayList;
import java.util.Scanner;

public class LibraryManagementMini {

    private static class Book {
        private final int id;
        private final String title;
        private final String author;
        private boolean issued;
        private String borrower;

        Book(int id, String title, String author) {
            this.id = id;
            this.title = title;
            this.author = author;
            this.issued = false;
            this.borrower = null;
        }

        int getId() {
            return id;
        }

        String getTitle() {
            return title;
        }

        boolean isIssued() {
            return issued;
        }

        boolean issueTo(String borrowerName) {
            if (issued) {
                return false;
            }
            issued = true;
            borrower = borrowerName;
            return true;
        }

        boolean returnBook() {
            if (!issued) {
                return false;
            }
            issued = false;
            borrower = null;
            return true;
        }

        void display() {
            String status = issued ? "Issued to " + borrower : "Available";
            System.out.printf("ID: %d | Title: %s | Author: %s | Status: %s%n",
                    id, title, author, status);
        }
    }

    private final ArrayList<Book> books = new ArrayList<>();

    private Book findBookById(int id) {
        for (Book book : books) {
            if (book.getId() == id) {
                return book;
            }
        }
        return null;
    }

    private void addBook(Scanner scanner) {
        System.out.print("Enter book ID: ");
        int id = scanner.nextInt();
        scanner.nextLine();

        if (findBookById(id) != null) {
            System.out.println("A book with this ID already exists.");
            return;
        }

        System.out.print("Enter book title: ");
        String title = scanner.nextLine().trim();

        System.out.print("Enter author name: ");
        String author = scanner.nextLine().trim();

        if (title.isEmpty() || author.isEmpty()) {
            System.out.println("Book title and author cannot be empty.");
            return;
        }

        books.add(new Book(id, title, author));
        System.out.println("Book added successfully.");
    }

    private void displayBooks(boolean availableOnly) {
        if (books.isEmpty()) {
            System.out.println("No books are registered in the library.");
            return;
        }

        System.out.println(availableOnly
                ? "\n--- Available Books ---"
                : "\n--- All Library Books ---");

        boolean found = false;
        for (Book book : books) {
            if (!availableOnly || !book.isIssued()) {
                book.display();
                found = true;
            }
        }

        if (!found) {
            System.out.println("No available books at the moment.");
        }
    }

    private void searchBook(Scanner scanner) {
        System.out.println("1. Search by ID");
        System.out.println("2. Search by title");
        System.out.print("Choose search type: ");
        int choice = scanner.nextInt();
        scanner.nextLine();

        boolean found = false;

        if (choice == 1) {
            System.out.print("Enter book ID: ");
            int id = scanner.nextInt();
            scanner.nextLine();

            Book book = findBookById(id);
            if (book != null) {
                book.display();
                found = true;
            }
        } else if (choice == 2) {
            System.out.print("Enter title or part of title: ");
            String query = scanner.nextLine().trim();

            if (query.isEmpty()) {
                System.out.println("Search text cannot be empty.");
                return;
            }

            for (Book book : books) {
                if (book.getTitle().toLowerCase().contains(query.toLowerCase())) {
                    book.display();
                    found = true;
                }
            }
        } else {
            System.out.println("Invalid search option.");
            return;
        }

        if (!found) {
            System.out.println("No matching book found.");
        }
    }

    private void issueBook(Scanner scanner) {
        System.out.print("Enter book ID to issue: ");
        int id = scanner.nextInt();
        scanner.nextLine();

        Book book = findBookById(id);
        if (book == null) {
            System.out.println("Book not found.");
            return;
        }

        if (book.isIssued()) {
            System.out.println("This book is already issued.");
            return;
        }

        System.out.print("Enter borrower's name: ");
        String borrower = scanner.nextLine().trim();

        if (borrower.isEmpty()) {
            System.out.println("Borrower's name cannot be empty.");
            return;
        }

        book.issueTo(borrower);
        System.out.println("Book issued successfully to " + borrower + ".");
    }

    private void returnBook(Scanner scanner) {
        System.out.print("Enter book ID to return: ");
        int id = scanner.nextInt();
        scanner.nextLine();

        Book book = findBookById(id);
        if (book == null) {
            System.out.println("Book not found.");
            return;
        }

        if (!book.returnBook()) {
            System.out.println("This book is not currently issued.");
            return;
        }

        System.out.println("Book returned successfully.");
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);
        LibraryManagementMini library = new LibraryManagementMini();
        boolean running = true;

        System.out.println("=== Mini Library Management System ===");

        while (running) {
            System.out.println("\n1. Add Book");
            System.out.println("2. Display All Books");
            System.out.println("3. Display Available Books");
            System.out.println("4. Search Book");
            System.out.println("5. Issue Book");
            System.out.println("6. Return Book");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            int choice = scanner.nextInt();
            scanner.nextLine();

            switch (choice) {
                case 1:
                    library.addBook(scanner);
                    break;
                case 2:
                    library.displayBooks(false);
                    break;
                case 3:
                    library.displayBooks(true);
                    break;
                case 4:
                    library.searchBook(scanner);
                    break;
                case 5:
                    library.issueBook(scanner);
                    break;
                case 6:
                    library.returnBook(scanner);
                    break;
                case 0:
                    running = false;
                    System.out.println("Exiting Library Management System.");
                    break;
                default:
                    System.out.println("Invalid option. Choose from 0 to 6.");
            }
        }

        scanner.close();
    }
}
