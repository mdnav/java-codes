import java.util.Scanner;

public class MultiplicationTable {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter the number for the multiplication table: ");
        int number = sc.nextInt();

        System.out.print("Enter the starting multiplier: ");
        int start = sc.nextInt();

        System.out.print("Enter the ending multiplier: ");
        int end = sc.nextInt();

        if (start > end) {
            System.out.println("Error: Starting multiplier must be less than or equal to ending multiplier.");
            sc.close();
            return;
        }

        System.out.println("\nMultiplication Table of " + number);
        System.out.println("------------------------------");

        for (int i = start; i <= end; i++) {
            long product = (long) number * i;
            System.out.printf("%d x %d = %d%n", number, i, product);
        }

        sc.close();
    }
}
