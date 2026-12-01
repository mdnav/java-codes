import java.util.Scanner;

public class SumNaturalNumbers {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter a positive integer N: ");
        int n = sc.nextInt();

        if (n < 1) {
            System.out.println("Error: N must be a positive integer.");
            sc.close();
            return;
        }

        // Method 1: Sum using a loop.
        long loopSum = 0;
        for (int i = 1; i <= n; i++) {
            loopSum += i;
        }

        // Method 2: Sum using the mathematical formula.
        long formulaSum = (long) n * (n + 1) / 2;

        System.out.println("\nSum of natural numbers from 1 to " + n);
        System.out.println("Using loop: " + loopSum);
        System.out.println("Using formula n(n + 1) / 2: " + formulaSum);

        if (loopSum == formulaSum) {
            System.out.println("Both methods produce the same result.");
        }

        sc.close();
    }
}
