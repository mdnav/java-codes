import java.util.Scanner;

public class MatrixRowColumnSum {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Matrix Row and Column Sums ===");
        System.out.print("Enter the number of rows: ");
        int rows = scanner.nextInt();

        System.out.print("Enter the number of columns: ");
        int columns = scanner.nextInt();

        if (rows <= 0 || columns <= 0) {
            System.out.println("Rows and columns must both be greater than zero.");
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

        System.out.println("\nEntered matrix:");
        for (int i = 0; i < rows; i++) {
            for (int j = 0; j < columns; j++) {
                System.out.printf("%6d", matrix[i][j]);
            }
            System.out.println();
        }

        System.out.println("\nSum of each row:");
        for (int i = 0; i < rows; i++) {
            long rowSum = 0;
            for (int j = 0; j < columns; j++) {
                rowSum += matrix[i][j];
            }
            System.out.println("Row " + (i + 1) + " sum: " + rowSum);
        }

        System.out.println("\nSum of each column:");
        for (int j = 0; j < columns; j++) {
            long columnSum = 0;
            for (int i = 0; i < rows; i++) {
                columnSum += matrix[i][j];
            }
            System.out.println("Column " + (j + 1) + " sum: " + columnSum);
        }

        scanner.close();
    }
}
