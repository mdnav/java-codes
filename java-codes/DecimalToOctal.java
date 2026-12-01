import java.util.Scanner;

public class DecimalToOctal {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter a decimal integer: ");
        int decimal = sc.nextInt();

        int original = decimal;
        StringBuilder octal = new StringBuilder();

        if (decimal == 0) {
            octal.append("0");
        } else {
            boolean negative = decimal < 0;
            long number = Math.abs((long) decimal);

            while (number > 0) {
                int remainder = (int) (number % 8);
                octal.insert(0, remainder);
                number /= 8;
            }

            if (negative) {
                octal.insert(0, "-");
            }
        }

        System.out.println("\nDecimal number: " + original);
        System.out.println("Octal representation: " + octal);

        if (original != 0) {
            System.out.println("\nConversion process (repeated division by 8):");
            long number = Math.abs((long) original);

            while (number > 0) {
                System.out.println(number + " / 8 = " + (number / 8)
                        + ", remainder = " + (number % 8));
                number /= 8;
            }

            System.out.println("Read the remainders from bottom to top.");
        }

        sc.close();
    }
}
