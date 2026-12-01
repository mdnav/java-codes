import java.util.Scanner;

public class SimpleInterest {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter principal amount: ");
        double principal = sc.nextDouble();

        System.out.print("Enter annual interest rate (%): ");
        double rate = sc.nextDouble();

        System.out.print("Enter time period (years): ");
        double time = sc.nextDouble();

        if (principal < 0 || rate < 0 || time < 0) {
            System.out.println("Error: Principal, rate, and time cannot be negative.");
            sc.close();
            return;
        }

        double simpleInterest = (principal * rate * time) / 100.0;
        double totalAmount = principal + simpleInterest;

        System.out.println("\n----- Simple Interest Calculation -----");
        System.out.printf("Principal: %.2f%n", principal);
        System.out.printf("Annual interest rate: %.2f%%%n", rate);
        System.out.printf("Time: %.2f years%n", time);
        System.out.printf("Simple interest: %.2f%n", simpleInterest);
        System.out.printf("Total amount: %.2f%n", totalAmount);

        sc.close();
    }
}
