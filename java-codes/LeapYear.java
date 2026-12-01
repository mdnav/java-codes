import java.util.Scanner;

public class LeapYear {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter a year: ");
        int year = sc.nextInt();

        if (year <= 0) {
            System.out.println("Error: Enter a positive year.");
            sc.close();
            return;
        }

        boolean leapYear;
        String explanation;

        if (year % 400 == 0) {
            leapYear = true;
            explanation = "The year is divisible by 400.";
        } else if (year % 100 == 0) {
            leapYear = false;
            explanation = "The year is divisible by 100 but not by 400.";
        } else if (year % 4 == 0) {
            leapYear = true;
            explanation = "The year is divisible by 4 but not by 100.";
        } else {
            leapYear = false;
            explanation = "The year is not divisible by 4.";
        }

        System.out.println("\nYear: " + year);
        System.out.println(explanation);

        if (leapYear) {
            System.out.println(year + " is a leap year.");
            System.out.println("February has 29 days.");
        } else {
            System.out.println(year + " is not a leap year.");
            System.out.println("February has 28 days.");
        }

        sc.close();
    }
}
