public class OverloadingDemo {

    // Method with two integer parameters
    public static int add(int first, int second) {
        return first + second;
    }

    // Overloaded method with three integer parameters
    public static int add(int first, int second, int third) {
        return first + second + third;
    }

    // Overloaded method with two double parameters
    public static double add(double first, double second) {
        return first + second;
    }

    // Overloaded method with an integer and a double parameter
    public static double add(int first, double second) {
        return first + second;
    }

    public static void main(String[] args) {
        System.out.println("=== Java Method Overloading Demo ===");

        int twoIntegers = add(10, 20);
        int threeIntegers = add(10, 20, 30);
        double twoDoubles = add(5.5, 4.5);
        double mixedValues = add(10, 2.75);

        System.out.println("Addition of two integers (10, 20): " + twoIntegers);
        System.out.println("Addition of three integers (10, 20, 30): " + threeIntegers);
        System.out.printf("Addition of two doubles (5.5, 4.5): %.2f%n", twoDoubles);
        System.out.printf("Addition of int and double (10, 2.75): %.2f%n", mixedValues);

        System.out.println("\nEach call uses a different overloaded add() method.");
    }
}
