import java.util.Scanner;

public class PerfectNumber {
    private static long sumProperDivisors(int number) {
        if (number <= 1) {
            return 0;
        }

        long sum = 1;

        for (int divisor = 2; divisor <= number / divisor; divisor++) {
            if (number % divisor == 0) {
                sum += divisor;

                int pairedDivisor = number / divisor;
                if (pairedDivisor != divisor) {
                    sum += pairedDivisor;
                }
            }
        }

        return sum;
    }

    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter a positive integer: ");
        int number = sc.nextInt();

        if (number <= 0) {
            System.out.println("Please enter a positive integer.");
        } else {
            long divisorSum = sumProperDivisors(number);

            System.out.println("Sum of proper divisors: " + divisorSum);

            if (divisorSum == number) {
                System.out.println(number + " is a perfect number.");
            } else {
                System.out.println(number + " is not a perfect number.");
            }
        }

        sc.close();
    }
}
