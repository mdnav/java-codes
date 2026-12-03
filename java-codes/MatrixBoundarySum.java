import java.util.Scanner;

public class MatrixBoundarySum {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Matrix Boundary Sum ===");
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

        long boundarySum = 0;
        long interiorSum = 0;

        System.out.println("\nEntered matrix:");
        for (int i = 0; i < rows; i++) {
            for (int j = 0; j < columns; j++) {
                System.out.printf("%6d", matrix[i][j]);

                boolean isBoundary = i == 0 || i == rows - 1
                        || j == 0 || j == columns - 1;

                if (isBoundary) {
                    boundarySum += matrix[i][j];
                } else {
                    interiorSum += matrix[i][j];
                }
            }
            System.out.println();
        }

        System.out.println("\nBoundary element sum: " + boundarySum);
        System.out.println("Interior element sum: " + interiorSum);
        System.out.println("Total matrix sum: " + (boundarySum + interiorSum));

        scanner.close();
    }
}
