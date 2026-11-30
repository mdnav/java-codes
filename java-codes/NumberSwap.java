import java.util.Scanner;

public class NumberSwap {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter the first number: ");
        int first = sc.nextInt();

        System.out.print("Enter the second number: ");
        int second = sc.nextInt();

        System.out.println("\nOriginal values:");
        System.out.println("First number: " + first);
        System.out.println("Second number: " + second);

        // Swap using a temporary variable.
        int temp = first;
        first = second;
        second = temp;

        System.out.println("\nAfter swapping using a temporary variable:");
        System.out.println("First number: " + first);
        System.out.println("Second number: " + second);

        // Reset values to demonstrate swapping without a temporary variable.
        System.out.print("\nEnter the first number again: ");
        int a = sc.nextInt();

        System.out.print("Enter the second number again: ");
        int b = sc.nextInt();

        // Swap using arithmetic operations.
        a = a + b;
        b = a - b;
        a = a - b;

        System.out.println("\nAfter swapping without a temporary variable:");
        System.out.println("First number: " + a);
        System.out.println("Second number: " + b);

        sc.close();
    }
}
