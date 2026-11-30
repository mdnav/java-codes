public class ArmstrongNumberRange {
    private static boolean isArmstrong(int number) {
        if (number < 0) {
            return false;
        }

        int digits = String.valueOf(number).length();
        int original = number;
        long sum = 0;

        while (number > 0) {
            int digit = number % 10;
            sum += (long) Math.pow(digit, digits);
            number /= 10;
        }

        return sum == original;
    }

    public static void main(String[] args) {
        java.util.Scanner sc = new java.util.Scanner(System.in);

        System.out.print("Enter the starting number: ");
        int start = sc.nextInt();

        System.out.print("Enter the ending number: ");
        int end = sc.nextInt();

        if (start > end) {
            System.out.println("Invalid range: start must be less than or equal to end.");
        } else {
            int count = 0;

            System.out.println("\nArmstrong numbers between " + start + " and " + end + ":");

            for (int number = start; number <= end; number++) {
                if (isArmstrong(number)) {
                    System.out.print(number + " ");
                    count++;
                }
            }

            System.out.println("\nTotal Armstrong numbers: " + count);
        }

        sc.close();
    }
}
