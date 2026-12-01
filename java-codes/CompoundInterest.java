import java.util.Scanner;

public class CompoundInterest {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter principal amount: ");
        double principal = sc.nextDouble();

        System.out.print("Enter annual interest rate (%): ");
        double rate = sc.nextDouble();

        System.out.print("Enter time period (years): ");
        double time = sc.nextDouble();

        System.out.println("\nCompounding frequency:");
        System.out.println("1. Annually");
        System.out.println("2. Semi-annually");
        System.out.println("3. Quarterly");
        System.out.println("4. Monthly");
        System.out.print("Choose an option (1-4): ");
        int choice = sc.nextInt();

        if (principal < 0 || rate < 0 || time < 0) {
            System.out.println("Error: Principal, rate, and time cannot be negative.");
            sc.close();
            return;
        }

        int frequency;
        String frequencyName;

        switch (choice) {
            case 1:
                frequency = 1;
                frequencyName = "Annually";
                break;
            case 2:
                frequency = 2;
                frequencyName = "Semi-annually";
                break;
            case 3:
                frequency = 4;
                frequencyName = "Quarterly";
                break;
            case 4:
                frequency = 12;
                frequencyName = "Monthly";
                break;
            default:
                System.out.println("Error: Invalid compounding frequency.");
                sc.close();
                return;
        }

        double compoundAmount = principal
                * Math.pow(1 + (rate / (100.0 * frequency)), frequency * time);
        double compoundInterest = compoundAmount - principal;
        double simpleInterest = (principal * rate * time) / 100.0;
        double simpleAmount = principal + simpleInterest;

        System.out.println("\n----- Compound Interest Calculation -----");
        System.out.printf("Principal: %.2f%n", principal);
        System.out.printf("Annual interest rate: %.2f%%%n", rate);
        System.out.printf("Time: %.2f years%n", time);
        System.out.println("Compounding frequency: " + frequencyName);
        System.out.printf("Compound interest: %.2f%n", compoundInterest);
        System.out.printf("Compound amount: %.2f%n", compoundAmount);

        System.out.println("\n----- Simple Interest Comparison -----");
        System.out.printf("Simple interest: %.2f%n", simpleInterest);
        System.out.printf("Simple amount: %.2f%n", simpleAmount);
        System.out.printf("Difference in interest: %.2f%n",
                compoundInterest - simpleInterest);

        sc.close();
    }
}
