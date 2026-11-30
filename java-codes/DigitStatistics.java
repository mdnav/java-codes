import java.util.Scanner;

public class DigitStatistics {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter an integer: ");
        long input = sc.nextLong();

        long number = Math.abs(input);
        int digitCount = 0;
        long digitSum = 0;
        long digitProduct = 1;
        int largestDigit = 0;
        int smallestDigit = 9;

        if (number == 0) {
            digitCount = 1;
            digitSum = 0;
            digitProduct = 0;
            largestDigit = 0;
            smallestDigit = 0;
        } else {
            while (number > 0) {
                int digit = (int) (number % 10);

                digitCount++;
                digitSum += digit;
                digitProduct *= digit;

                if (digit > largestDigit) {
                    largestDigit = digit;
                }

                if (digit < smallestDigit) {
                    smallestDigit = digit;
                }

                number /= 10;
            }
        }

        System.out.println("\nDigit count: " + digitCount);
        System.out.println("Sum of digits: " + digitSum);
        System.out.println("Product of digits: " + digitProduct);
        System.out.println("Largest digit: " + largestDigit);
        System.out.println("Smallest digit: " + smallestDigit);

        sc.close();
    }
}
