import java.util.Scanner;

public class PrimeNumberRange {
    private static boolean isPrime(int number) {
        if (number < 2) {
            return false;
        }

        for (int i = 2; i <= number / i; i++) {
            if (number % i == 0) {
                return false;
            }
        }

        return true;
    }

    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter the starting number: ");
        int start = sc.nextInt();

        System.out.print("Enter the ending number: ");
        int end = sc.nextInt();

        if (start > end) {
            System.out.println("Invalid range: starting number must be less than or equal to ending number.");
        } else {
            int count = 0;

            System.out.println("\nPrime numbers between " + start + " and " + end + ":");

            for (int number = start; number <= end; number++) {
                if (isPrime(number)) {
                    System.out.print(number + " ");
                    count++;
                }
            }

            System.out.println("\nTotal prime numbers: " + count);
        }

        sc.close();
    }
}
