import java.util.Scanner;

public class SumEvenOddRange {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter the start of the range: ");
        int start = sc.nextInt();

        System.out.print("Enter the end of the range: ");
        int end = sc.nextInt();

        if (start > end) {
            System.out.println("Error: Start must be less than or equal to end.");
            sc.close();
            return;
        }

        long evenSum = 0;
        long oddSum = 0;
        int evenCount = 0;
        int oddCount = 0;

        System.out.println("\nNumbers in range " + start + " to " + end + ":");

        for (int number = start; ; number++) {
            if (number % 2 == 0) {
                evenSum += number;
                evenCount++;
            } else {
                oddSum += number;
                oddCount++;
            }

            if (number == end) {
                break;
            }
        }

        System.out.println("\nEven numbers count: " + evenCount);
        System.out.println("Sum of even numbers: " + evenSum);
        System.out.println("Odd numbers count: " + oddCount);
        System.out.println("Sum of odd numbers: " + oddSum);

        sc.close();
    }
}
