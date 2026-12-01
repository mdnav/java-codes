import java.util.Scanner;

public class DaysInMonth {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);

        System.out.print("Enter month number (1-12): ");
        int month = sc.nextInt();

        System.out.print("Enter year: ");
        int year = sc.nextInt();

        if (month < 1 || month > 12) {
            System.out.println("Error: Month must be between 1 and 12.");
            sc.close();
            return;
        }

        if (year <= 0) {
            System.out.println("Error: Enter a positive year.");
            sc.close();
            return;
        }

        String[] monthNames = {
            "January", "February", "March", "April", "May", "June",
            "July", "August", "September", "October", "November", "December"
        };

        int days;

        switch (month) {
            case 2:
                boolean leapYear = (year % 400 == 0)
                        || (year % 4 == 0 && year % 100 != 0);
                days = leapYear ? 29 : 28;
                break;
            case 4:
            case 6:
            case 9:
            case 11:
                days = 30;
                break;
            default:
                days = 31;
        }

        System.out.println("\nMonth: " + monthNames[month - 1]);
        System.out.println("Year: " + year);
        System.out.println("Number of days: " + days);
    }
}
