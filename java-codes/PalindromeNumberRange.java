import java.util.Scanner;

public class PalindromeNumberRange {
    private static boolean isPalindrome(int number) {
        if (number < 0) {
            return false;
        }

        int original = number;
        long reversed = 0;

        while (number > 0) {
            int digit = number % 10;
            reversed = reversed * 10 + digit;
            number /= 10;
        }

        return original == reversed;
    }

    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter the starting number: ");
        int start = sc.nextInt();

        System.out.print("Enter the ending number: ");
        int end = sc.nextInt();

        if (start > end) {
            System.out.println("Invalid range: start must be less than or equal to end.");
        } else {
            int count = 0;

            System.out.println("\nPalindrome numbers between " + start + " and " + end + ":");

            for (int number = start; number <= end; number++) {
                if (isPalindrome(number)) {
                    System.out.print(number + " ");
                    count++;
                }
            }

            System.out.println("\nTotal palindrome numbers: " + count);
        }

        sc.close();
    }
}
