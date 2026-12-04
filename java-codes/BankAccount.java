import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;

public class BankAccount {

    private static class Transaction {
        private final String type;
        private final double amount;
        private final double balanceAfter;
        private final String description;

        Transaction(String type, double amount, double balanceAfter, String description) {
            this.type = type;
            this.amount = amount;
            this.balanceAfter = balanceAfter;
            this.description = description;
        }

        void display() {
            System.out.printf("%-12s Amount: %10.2f | Balance: %10.2f | %s%n",
                    type, amount, balanceAfter, description);
        }
    }

    private final String accountNumber;
    private final String accountHolder;
    private double balance;
    private final List<Transaction> transactions = new ArrayList<>();

    public BankAccount(String accountNumber, String accountHolder, double openingBalance) {
        this.accountNumber = accountNumber;
        this.accountHolder = accountHolder;
        this.balance = openingBalance;
        transactions.add(new Transaction("OPENING", openingBalance, balance,
                "Account opened"));
    }

    public void deposit(double amount) {
        if (!Double.isFinite(amount) || amount <= 0) {
            System.out.println("Deposit amount must be a positive finite value.");
            return;
        }

        if (!Double.isFinite(balance + amount)) {
            System.out.println("Deposit rejected: balance limit would be exceeded.");
            return;
        }

        balance += amount;
        transactions.add(new Transaction("DEPOSIT", amount, balance, "Cash deposit"));
        System.out.printf("Deposit successful. New balance: %.2f%n", balance);
    }

    public void withdraw(double amount) {
        if (!Double.isFinite(amount) || amount <= 0) {
            System.out.println("Withdrawal amount must be a positive finite value.");
            return;
        }

        if (amount > balance) {
            System.out.println("Insufficient balance. Withdrawal cancelled.");
            return;
        }

        balance -= amount;
        transactions.add(new Transaction("WITHDRAWAL", amount, balance, "Cash withdrawal"));
        System.out.printf("Withdrawal successful. New balance: %.2f%n", balance);
    }

    public void checkBalance() {
        System.out.printf("Available balance: %.2f%n", balance);
    }

    public void displayAccountDetails() {
        System.out.println("\n--- Account Details ---");
        System.out.println("Account number : " + accountNumber);
        System.out.println("Account holder : " + accountHolder);
        System.out.printf("Current balance: %.2f%n", balance);
    }

    public void displayTransactionHistory() {
        System.out.println("\n--- Transaction History ---");
        if (transactions.isEmpty()) {
            System.out.println("No transactions available.");
            return;
        }

        for (Transaction transaction : transactions) {
            transaction.display();
        }
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Bank Account Management ===");
        System.out.print("Enter account number: ");
        String accountNumber = scanner.nextLine().trim();

        System.out.print("Enter account holder name: ");
        String accountHolder = scanner.nextLine().trim();

        if (accountNumber.isEmpty() || accountHolder.isEmpty()) {
            System.out.println("Account number and account holder name cannot be empty.");
            scanner.close();
            return;
        }

        System.out.print("Enter opening balance: ");
        double openingBalance = scanner.nextDouble();

        if (!Double.isFinite(openingBalance) || openingBalance < 0) {
            System.out.println("Opening balance must be a non-negative finite value.");
            scanner.close();
            return;
        }

        BankAccount account = new BankAccount(accountNumber, accountHolder, openingBalance);
        boolean running = true;

        while (running) {
            System.out.println("\n--- Banking Menu ---");
            System.out.println("1. Deposit");
            System.out.println("2. Withdraw");
            System.out.println("3. Check Balance");
            System.out.println("4. Account Details");
            System.out.println("5. Transaction History");
            System.out.println("0. Exit");
            System.out.print("Choose an option: ");

            int choice = scanner.nextInt();

            switch (choice) {
                case 1:
                    System.out.print("Enter deposit amount: ");
                    account.deposit(scanner.nextDouble());
                    break;
                case 2:
                    System.out.print("Enter withdrawal amount: ");
                    account.withdraw(scanner.nextDouble());
                    break;
                case 3:
                    account.checkBalance();
                    break;
                case 4:
                    account.displayAccountDetails();
                    break;
                case 5:
                    account.displayTransactionHistory();
                    break;
                case 0:
                    running = false;
                    System.out.println("Thank you for using the banking application.");
                    break;
                default:
                    System.out.println("Invalid option. Choose from 0 to 5.");
            }
        }

        scanner.close();
    }
}
