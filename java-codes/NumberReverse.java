import java.util.Scanner;

public class NumberReverse {
    private static long reverseNumber(long number) {
        long reversed = 0;

        while (number != 0) {
            long digit = number % 10;
            reversed = reversed * 10 + digit;
            number /= 10;
        }

        return reversed;
    }

    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter an integer: ");
        long number = sc.nextLong();

        try {
            long reversed = reverseNumber(number);

            System.out.println("Original number: " + number);
            System.out.println("Reversed number: " + reversed);
        } catch (ArithmeticException e) {
            System.out.println("Error: Reversing this number causes overflow.");
        }

        sc.close();
    }
}
