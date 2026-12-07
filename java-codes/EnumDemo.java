public class EnumDemo {

    // A simple enum containing predefined constants.
    enum Day {
        MONDAY, TUESDAY, WEDNESDAY, THURSDAY, FRIDAY, SATURDAY, SUNDAY
    }

    // An enum can have fields, a constructor, and methods.
    enum Priority {
        LOW(1, "Can be handled later"),
        MEDIUM(2, "Should be handled soon"),
        HIGH(3, "Needs immediate attention");

        private final int level;
        private final String description;

        Priority(int level, String description) {
            this.level = level;
            this.description = description;
        }

        public int getLevel() {
            return level;
        }

        public String getDescription() {
            return description;
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Java Enum Demo ===");

        // 1. Using an enum constant.
        Day today = Day.MONDAY;
        System.out.println("\n--- Enum Constant ---");
        System.out.println("Today: " + today);

        // 2. values() returns all enum constants.
        System.out.println("\n--- values() Method ---");
        for (Day day : Day.values()) {
            System.out.println(day);
        }

        // 3. valueOf() converts a matching name into an enum constant.
        System.out.println("\n--- valueOf() Method ---");
        Day selectedDay = Day.valueOf("FRIDAY");
        System.out.println("Selected day: " + selectedDay);

        // 4. ordinal() returns the zero-based position of a constant.
        System.out.println("\n--- ordinal() Method ---");
        System.out.println("Position of " + selectedDay + ": "
                + selectedDay.ordinal());

        // 5. Enums work naturally with switch statements.
        System.out.println("\n--- Enum with switch ---");
        switch (today) {
            case MONDAY:
                System.out.println("Start the week with a plan.");
                break;
            case SATURDAY:
            case SUNDAY:
                System.out.println("Enjoy the weekend!");
                break;
            default:
                System.out.println("Keep making progress.");
        }

        // 6. Enum constants can store additional data.
        System.out.println("\n--- Enum with Fields and Methods ---");
        for (Priority priority : Priority.values()) {
            System.out.println(priority
                    + " | Level: " + priority.getLevel()
                    + " | " + priority.getDescription());
        }

        // 7. Comparing enum constants.
        System.out.println("\n--- Comparing Enum Constants ---");
        Priority taskPriority = Priority.HIGH;
        if (taskPriority == Priority.HIGH) {
            System.out.println("This task is a high priority.");
        }

        System.out.println("\nEnum demonstration completed.");
    }
}
