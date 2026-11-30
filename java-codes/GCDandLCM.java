import java.util.Scanner;

public class GCDandLCM {
    private static long gcd(long a, long b) {
        a = Math.abs(a);
        b = Math.abs(b);

        while (b != 0) {
            long remainder = a % b;
            a = b;
            b = remainder;
        }

        return a;
    }

    private static long lcm(long a, long b) {
        if (a == 0 || b == 0) {
            return 0;
        }

        // Divide before multiplying to reduce the chance of overflow.
        return Math.abs((a / gcd(a, b)) * b);
    }

    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter the first integer: ");
        long first = sc.nextLong();

        System.out.print("Enter the second integer: ");
        long second = sc.nextLong();

        long gcdResult = gcd(first, second);
        long lcmResult = lcm(first, second);

        System.out.println("\nGCD: " + gcdResult);
        System.out.println("LCM: " + lcmResult);

        sc.close();
    }
}
