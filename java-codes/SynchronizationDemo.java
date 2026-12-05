public class SynchronizationDemo {

    // Shared resource accessed by multiple threads.
    private static class SharedCounter {
        private int count = 0;

        // synchronized ensures only one thread at a time can execute
        // this method on the same SharedCounter object.
        public synchronized void increment() {
            count++;
        }

        public synchronized int getCount() {
            return count;
        }
    }

    private static class CounterTask implements Runnable {
        private final SharedCounter counter;
        private final int increments;

        CounterTask(SharedCounter counter, int increments) {
            this.counter = counter;
            this.increments = increments;
        }

        @Override
        public void run() {
            for (int i = 0; i < increments; i++) {
                counter.increment();
            }

            System.out.println(Thread.currentThread().getName()
                    + " finished " + increments + " increments.");
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Java Thread Synchronization Demo ===");

        SharedCounter sharedCounter = new SharedCounter();
        int incrementsPerThread = 100000;

        Thread threadOne = new Thread(
                new CounterTask(sharedCounter, incrementsPerThread), "Worker-1");
        Thread threadTwo = new Thread(
                new CounterTask(sharedCounter, incrementsPerThread), "Worker-2");
        Thread threadThree = new Thread(
                new CounterTask(sharedCounter, incrementsPerThread), "Worker-3");

        threadOne.start();
        threadTwo.start();
        threadThree.start();

        try {
            threadOne.join();
            threadTwo.join();
            threadThree.join();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.out.println("Main thread was interrupted while waiting.");
            return;
        }

        int expected = incrementsPerThread * 3;
        int actual = sharedCounter.getCount();

        System.out.println("\nExpected counter value: " + expected);
        System.out.println("Actual counter value:   " + actual);

        if (actual == expected) {
            System.out.println("Success: synchronized updates preserved every increment.");
        } else {
            System.out.println("The counter value did not match the expected result.");
        }
    }
}
