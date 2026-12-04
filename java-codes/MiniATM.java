import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;

public class MiniATM {

    private static class ATM {
        private final String accountHolder;
        private final String accountNumber;
        private String pin;
        private double balance;
        private final List<String> transactionHistory = new ArrayList<>();
        private static final double DAILY_WITHDRAWAL_LIMIT = 20000.00;
        private double withdrawnToday = 0.00;
        private static final int MAX_PIN_ATTEMPTS = 3;

        ATM(String accountHolder, String accountNumber, String pin, double openingBalance) {
            this.accountHolder = accountHolder;
            this.accountNumber = accountNumber;
            this.pin = pin;
            this.balance = openingBalance;
            transactionHistory.add(String.format("Account opened with balance: %.2f", openingBalance));
        }

        boolean authenticate(Scanner scanner) {
            for (int attempt = 1; attempt <= MAX_PIN_ATTEMPTS; attempt++) {
                System.out.print("Enter your 4-digit PIN: ");
                String enteredPin = scanner.nextLine();

                if (pin.equals(enteredPin)) {
                    System.out.println("Authentication successful. Welcome, " + accountHolder + "!");
                    return true;
                }

                int remaining = MAX_PIN_ATTEMPTS - attempt;
                System.out.println("Incorrect PIN. Attempts remaining: " + remaining);
            }

            System.out.println("Too many incorrect attempts. Access blocked.");
            return false;
        }

        void checkBalance() {
            System.out.printf("Available balance: %.2f%n", balance);
        }

        void deposit(double amount) {
            if (!Double.isFinite(amount) || amount <= 0) {
                System.out.println("Deposit amount must be a positive finite value.");
                return;
            }

            if (!Double.isFinite(balance + amount)) {
                System.out.println("Deposit rejected: balance limit would be exceeded.");
                return;
            }

            balance += amount;
            transactionHistory.add(String.format("Deposit: +%.2f | Balance: %.2f", amount, balance));
            System.out.printf("Deposit successful. New balance: %.2f%n", balance);
        }

        void withdraw(double amount) {
            if (!Double.isFinite(amount) || amount <= 0) {
                System.out.println("Withdrawal amount must be a positive finite value.");
                return;
            }

            if (amount > balance) {
                System.out.println("Insufficient balance. Withdrawal cancelled.");
                return;
            }

            if (withdrawnToday + amount > DAILY_WITHDRAWAL_LIMIT) {
                System.out.printf("Daily withdrawal limit is %.2f. Already withdrawn: %.2f%n",
                        DAILY_WITHDRAWAL_LIMIT, withdrawnToday);
                return;
            }

            balance -= amount;
            withdrawnToday += amount;
            transactionHistory.add(String.format("Withdrawal: -%.2f | Balance: %.2f", amount, balance));
            System.out.printf("Please collect your cash. Remaining balance: %.2f%n", balance);
        }

        void changePin(Scanner scanner) {
            System.out.print("Enter current PIN: ");
            String currentPin = scanner.nextLine();

            if (!pin.equals(currentPin)) {
                System.out.println("Current PIN is incorrect.");
                return;
            }

            System.out.print("Enter new 4-digit PIN: ");
            String newPin = scanner.nextLine();

            if (!newPin.matches("\\d{4}") || newPin.equals(pin)) {
                System.out.println("New PIN must be four digits and different from the current PIN.");
                return;
            }

            System.out.print("Confirm new PIN: ");
            String confirmPin = scanner.nextLine();

            if (!newPin.equals(confirmPin)) {
                System.out.println("PIN confirmation does not match.");
                return;
            }

            pin = newPin;
            transactionHistory.add("PIN changed");
            System.out.println("PIN changed successfully.");
        }

        void showTransactionHistory() {
            System.out.println("\n--- Transaction History ---");
            if (transactionHistory.isEmpty()) {
                System.out.println("No transactions available.");
                return;
            }

            for (int i = 0; i < transactionHistory.size(); i++) {
                System.out.println((i + 1) + ". " + transactionHistory.get(i));
            }
        }

        void showAccountDetails() {
            System.out.println("\n--- Account Details ---");
            System.out.println("Account holder: " + accountHolder);
            System.out.println("Account number: " + accountNumber);
            checkBalance();
        }
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Welcome to Java Mini ATM ===");
        System.out.print("Enter account holder name: ");
        String name = scanner.nextLine().trim();

        System.out.print("Enter account number: ");
        String accountNumber = scanner.nextLine().trim();

        System.out.print("Set a 4-digit PIN: ");
        String pin = scanner.nextLine();

        if (name.isEmpty() || accountNumber.isEmpty() || !pin.matches("\\d{4}")) {
            System.out.println("Invalid setup. Name and account number are required; PIN must be four digits.");
            scanner.close();
            return;
        }

        System.out.print("Enter opening balance: ");
        double openingBalance;

        try {
            openingBalance = Double.parseDouble(scanner.nextLine());
        } catch (NumberFormatException exception) {
            System.out.println("Invalid opening balance.");
            scanner.close();
            return;
        }

        if (!Double.isFinite(openingBalance) || openingBalance < 0) {
            System.out.println("Opening balance must be a non-negative finite value.");
            scanner.close();
            return;
        }

        ATM atm = new ATM(name, accountNumber, pin, openingBalance);

        if (!atm.authenticate(scanner)) {
            scanner.close();
            return;
        }

        boolean running = true;
        while (running) {
            System.out.println("\n--- ATM Menu ---");
            System.out.println("1. Check Balance");
            System.out.println("2. Deposit Money");
            System.out.println("3. Withdraw Money");
            System.out.println("4. Transaction History");
            System.out.println("5. Account Details");
            System.out.println("6. Change PIN");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            String choice = scanner.nextLine();

            switch (choice) {
                case "1":
                    atm.checkBalance();
                    break;
                case "2":
                    System.out.print("Enter deposit amount: ");
                    try {
                        atm.deposit(Double.parseDouble(scanner.nextLine()));
                    } catch (NumberFormatException exception) {
                        System.out.println("Please enter a valid amount.");
                    }
                    break;
                case "3":
                    System.out.print("Enter withdrawal amount: ");
                    try {
                        atm.withdraw(Double.parseDouble(scanner.nextLine()));
                    } catch (NumberFormatException exception) {
                        System.out.println("Please enter a valid amount.");
                    }
                    break;
                case "4":
                    atm.showTransactionHistory();
                    break;
                case "5":
                    atm.showAccountDetails();
                    break;
                case "6":
                    atm.changePin(scanner);
                    break;
                case "0":
                    running = false;
                    System.out.println("Thank you for using Java Mini ATM. Goodbye!");
                    break;
                default:
                    System.out.println("Invalid option. Choose from 0 to 6.");
            }
        }

        scanner.close();
    }
}
