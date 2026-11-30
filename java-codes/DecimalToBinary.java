import java.util.Scanner;

public class DecimalToBinary {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter a decimal integer: ");
        int decimal = sc.nextInt();

        int original = decimal;
        StringBuilder binary = new StringBuilder();

        if (decimal == 0) {
            binary.append("0");
        } else {
            boolean negative = decimal < 0;
            long number = Math.abs((long) decimal);

            while (number > 0) {
                int remainder = (int) (number % 2);
                binary.insert(0, remainder);
                number /= 2;
            }

            if (negative) {
                binary.insert(0, "-");
            }
        }

        System.out.println("\nDecimal number: " + original);
        System.out.println("Binary representation: " + binary);

        // Demonstrate the repeated division-by-2 method.
        if (original != 0) {
            System.out.println("\nConversion process (repeated division by 2):");
            long number = Math.abs((long) original);
            while (number > 0) {
                System.out.println(number + " / 2 = " + (number / 2)
                        + ", remainder = " + (number % 2));
                number /= 2;
            }
            System.out.println("Read the remainders from bottom to top.");
        }

        sc.close();
    }
}
