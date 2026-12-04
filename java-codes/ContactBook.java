import java.util.ArrayList;
import java.util.Scanner;

public class ContactBook {

    private static class Contact {
        private final int id;
        private String name;
        private String phoneNumber;
        private String email;

        Contact(int id, String name, String phoneNumber, String email) {
            this.id = id;
            this.name = name;
            this.phoneNumber = phoneNumber;
            this.email = email;
        }

        int getId() {
            return id;
        }

        String getPhoneNumber() {
            return phoneNumber;
        }

        void update(String name, String phoneNumber, String email) {
            this.name = name;
            this.phoneNumber = phoneNumber;
            this.email = email;
        }

        boolean matchesName(String query) {
            return name.toLowerCase().contains(query.toLowerCase());
        }

        boolean matchesPhone(String query) {
            return phoneNumber.contains(query);
        }

        void display() {
            System.out.printf("ID: %d | Name: %s | Phone: %s | Email: %s%n",
                    id, name, phoneNumber, email.isEmpty() ? "Not provided" : email);
        }
    }

    private final ArrayList<Contact> contacts = new ArrayList<>();
    private int nextId = 1;

    private Contact findById(int id) {
        for (Contact contact : contacts) {
            if (contact.getId() == id) {
                return contact;
            }
        }
        return null;
    }

    private Contact findByPhone(String phoneNumber) {
        for (Contact contact : contacts) {
            if (contact.getPhoneNumber().equals(phoneNumber)) {
                return contact;
            }
        }
        return null;
    }

    private void addContact(Scanner scanner) {
        System.out.print("Enter contact name: ");
        String name = scanner.nextLine().trim();

        System.out.print("Enter phone number: ");
        String phone = scanner.nextLine().trim();

        System.out.print("Enter email (optional): ");
        String email = scanner.nextLine().trim();

        if (name.isEmpty() || phone.isEmpty()) {
            System.out.println("Name and phone number are required.");
            return;
        }

        if (findByPhone(phone) != null) {
            System.out.println("A contact with this phone number already exists.");
            return;
        }

        contacts.add(new Contact(nextId++, name, phone, email));
        System.out.println("Contact added successfully.");
    }

    private void displayContacts() {
        if (contacts.isEmpty()) {
            System.out.println("Your contact book is empty.");
            return;
        }

        System.out.println("\n--- All Contacts ---");
        for (Contact contact : contacts) {
            contact.display();
        }
    }

    private void searchContacts(Scanner scanner) {
        System.out.println("1. Search by name");
        System.out.println("2. Search by phone number");
        System.out.print("Choose search type: ");
        String choice = scanner.nextLine().trim();

        System.out.print("Enter search text: ");
        String query = scanner.nextLine().trim();

        if (query.isEmpty()) {
            System.out.println("Search text cannot be empty.");
            return;
        }

        boolean found = false;
        for (Contact contact : contacts) {
            boolean matches;

            if (choice.equals("1")) {
                matches = contact.matchesName(query);
            } else if (choice.equals("2")) {
                matches = contact.matchesPhone(query);
            } else {
                System.out.println("Invalid search option.");
                return;
            }

            if (matches) {
                contact.display();
                found = true;
            }
        }

        if (!found) {
            System.out.println("No matching contacts found.");
        }
    }

    private void updateContact(Scanner scanner) {
        System.out.print("Enter contact ID to update: ");
        String input = scanner.nextLine().trim();

        int id;
        try {
            id = Integer.parseInt(input);
        } catch (NumberFormatException exception) {
            System.out.println("Please enter a valid contact ID.");
            return;
        }

        Contact contact = findById(id);
        if (contact == null) {
            System.out.println("Contact not found.");
            return;
        }

        System.out.print("Enter new name: ");
        String name = scanner.nextLine().trim();

        System.out.print("Enter new phone number: ");
        String phone = scanner.nextLine().trim();

        System.out.print("Enter new email (optional): ");
        String email = scanner.nextLine().trim();

        if (name.isEmpty() || phone.isEmpty()) {
            System.out.println("Name and phone number are required.");
            return;
        }

        Contact existing = findByPhone(phone);
        if (existing != null && existing.getId() != id) {
            System.out.println("Another contact already uses this phone number.");
            return;
        }

        contact.update(name, phone, email);
        System.out.println("Contact updated successfully.");
    }

    private void deleteContact(Scanner scanner) {
        System.out.print("Enter contact ID to delete: ");
        String input = scanner.nextLine().trim();

        int id;
        try {
            id = Integer.parseInt(input);
        } catch (NumberFormatException exception) {
            System.out.println("Please enter a valid contact ID.");
            return;
        }

        Contact contact = findById(id);
        if (contact == null) {
            System.out.println("Contact not found.");
            return;
        }

        contacts.remove(contact);
        System.out.println("Contact deleted successfully.");
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);
        ContactBook contactBook = new ContactBook();
        boolean running = true;

        System.out.println("=== Contact Book Application ===");

        while (running) {
            System.out.println("\n1. Add Contact");
            System.out.println("2. Display All Contacts");
            System.out.println("3. Search Contact");
            System.out.println("4. Update Contact");
            System.out.println("5. Delete Contact");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            String choice = scanner.nextLine().trim();

            switch (choice) {
                case "1":
                    contactBook.addContact(scanner);
                    break;
                case "2":
                    contactBook.displayContacts();
                    break;
                case "3":
                    contactBook.searchContacts(scanner);
                    break;
                case "4":
                    contactBook.updateContact(scanner);
                    break;
                case "5":
                    contactBook.deleteContact(scanner);
                    break;
                case "0":
                    running = false;
                    System.out.println("Exiting Contact Book. Goodbye!");
                    break;
                default:
                    System.out.println("Invalid option. Choose from 0 to 5.");
            }
        }

        scanner.close();
    }
}
