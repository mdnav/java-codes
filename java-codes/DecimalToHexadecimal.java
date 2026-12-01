import java.util.Scanner;

public class DecimalToHexadecimal {
    private static final char[] HEX_DIGITS = "0123456789ABCDEF".toCharArray();

    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter a decimal integer: ");
        int decimal = sc.nextInt();

        int original = decimal;
        StringBuilder hexadecimal = new StringBuilder();

        if (decimal == 0) {
            hexadecimal.append("0");
        } else {
            boolean negative = decimal < 0;
            long number = Math.abs((long) decimal);

            while (number > 0) {
                int remainder = (int) (number % 16);
                hexadecimal.insert(0, HEX_DIGITS[remainder]);
                number /= 16;
            }

            if (negative) {
                hexadecimal.insert(0, "-");
            }
        }

        System.out.println("\nDecimal number: " + original);
        System.out.println("Hexadecimal representation: " + hexadecimal);

        if (original != 0) {
            System.out.println("\nConversion process (repeated division by 16):");
            long number = Math.abs((long) original);

            while (number > 0) {
                int remainder = (int) (number % 16);
                System.out.println(number + " / 16 = " + (number / 16)
                        + ", remainder = " + remainder
                        + " (" + HEX_DIGITS[remainder] + ")");
                number /= 16;
            }

            System.out.println("Read the remainders from bottom to top.");
        }

        sc.close();
    }
}
