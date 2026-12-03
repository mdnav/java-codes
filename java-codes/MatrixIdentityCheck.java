import java.util.Scanner;

public class MatrixIdentityCheck {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Identity Matrix Checker ===");
        System.out.print("Enter the number of rows: ");
        int rows = scanner.nextInt();

        System.out.print("Enter the number of columns: ");
        int columns = scanner.nextInt();

        if (rows <= 0 || columns <= 0) {
            System.out.println("Rows and columns must both be greater than zero.");
            scanner.close();
            return;
        }

        if (rows != columns) {
            System.out.println("A matrix must be square to be an identity matrix.");
            scanner.close();
            return;
        }

        int[][] matrix = new int[rows][columns];

        System.out.println("\nEnter the matrix elements:");
        for (int i = 0; i < rows; i++) {
            for (int j = 0; j < columns; j++) {
                System.out.print("Element [" + i + "][" + j + "]: ");
                matrix[i][j] = scanner.nextInt();
            }
        }

        boolean isIdentity = true;

        System.out.println("\nEntered matrix:");
        for (int i = 0; i < rows; i++) {
            for (int j = 0; j < columns; j++) {
                System.out.printf("%5d", matrix[i][j]);

                // Diagonal elements must be 1; all other elements must be 0.
                if (i == j && matrix[i][j] != 1) {
                    isIdentity = false;
                } else if (i != j && matrix[i][j] != 0) {
                    isIdentity = false;
                }
            }
            System.out.println();
        }

        if (isIdentity) {
            System.out.println("\nThe matrix is an identity matrix.");
        } else {
            System.out.println("\nThe matrix is NOT an identity matrix.");
        }

        scanner.close();
    }
}
