import java.util.Scanner;

public class LargestOfThree {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter first number: ");
        int a = sc.nextInt();

        System.out.print("Enter second number: ");
        int b = sc.nextInt();

        System.out.print("Enter third number: ");
        int c = sc.nextInt();

        int largest = Math.max(a, Math.max(b, c));
        int smallest = Math.min(a, Math.min(b, c));

        System.out.println("\nLargest number: " + largest);
        System.out.println("Smallest number: " + smallest);

        if (a == b && b == c) {
            System.out.println("All three numbers are equal.");
        } else if (a == b || a == c || b == c) {
            System.out.println("Two of the numbers are equal.");
        } else {
            System.out.println("All three numbers are different.");
        }

        sc.close();
    }
}
