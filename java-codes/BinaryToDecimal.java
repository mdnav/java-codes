import java.math.BigInteger;
import java.util.Scanner;

public class BinaryToDecimal {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter a binary number: ");
        String binary = sc.nextLine().trim();

        if (binary.isEmpty()) {
            System.out.println("Error: Binary input cannot be empty.");
            sc.close();
            return;
        }

        // Validate that the input contains only binary digits.
        for (int i = 0; i < binary.length(); i++) {
            char digit = binary.charAt(i);
            if (digit != '0' && digit != '1') {
                System.out.println("Error: Invalid binary number. Use only 0 and 1.");
                sc.close();
                return;
            }
        }

        BigInteger decimal = BigInteger.ZERO;
        BigInteger two = BigInteger.valueOf(2);

        System.out.println("\nConversion process:");
        for (int i = 0; i < binary.length(); i++) {
            int digit = binary.charAt(i) - '0';
            decimal = decimal.multiply(two).add(BigInteger.valueOf(digit));
            System.out.println("Step " + (i + 1) + ": " + binary.charAt(i)
                    + " -> accumulated decimal value = " + decimal);
        }

        System.out.println("\nBinary number: " + binary);
        System.out.println("Decimal representation: " + decimal);

        sc.close();
    }
}
