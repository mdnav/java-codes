import java.util.Scanner;

public class StringRotation {

    // Two strings are rotations if they have equal length and the second
    // appears inside the first string concatenated with itself.
    public static boolean isRotation(String original, String candidate) {
        if (original == null || candidate == null) {
            return false;
        }

        if (original.length() != candidate.length()) {
            return false;
        }

        // Two empty strings are rotations of each other.
        if (original.isEmpty()) {
            return true;
        }

        return (original + original).contains(candidate);
    }

    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== String Rotation Checker ===");
        System.out.print("Enter the original string: ");
        String original = scanner.nextLine();

        System.out.print("Enter the candidate string: ");
        String candidate = scanner.nextLine();

        if (isRotation(original, candidate)) {
            System.out.println("\nThe second string IS a rotation of the first string.");
        } else {
            System.out.println("\nThe second string is NOT a rotation of the first string.");
        }

        scanner.close();
    }
}
