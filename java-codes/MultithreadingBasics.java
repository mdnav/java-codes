public class MultithreadingBasics {

    // First task implemented by extending the Thread class.
    private static class NumberThread extends Thread {
        @Override
        public void run() {
            for (int i = 1; i <= 5; i++) {
                System.out.println(getName() + " - Number: " + i);
                pauseBriefly();
            }
        }
    }

    // Second task implemented using the Runnable interface.
    private static class MessageTask implements Runnable {
        @Override
        public void run() {
            for (int i = 1; i <= 5; i++) {
                System.out.println(Thread.currentThread().getName()
                        + " - Message: Hello from Runnable");
                pauseBriefly();
            }
        }
    }

    private static void pauseBriefly() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException exception) {
            // Restore the interrupted status so calling code can detect it.
            Thread.currentThread().interrupt();
            System.out.println(Thread.currentThread().getName() + " was interrupted.");
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Java Multithreading Basics ===");

        NumberThread threadOne = new NumberThread();
        threadOne.setName("Thread-Extends");

        Thread threadTwo = new Thread(new MessageTask(), "Thread-Runnable");

        System.out.println("Main thread: " + Thread.currentThread().getName());

        threadOne.start();
        threadTwo.start();

        // Wait for both worker threads to finish before ending the program.
        try {
            threadOne.join();
            threadTwo.join();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.out.println("Main thread was interrupted while waiting.");
        }

        System.out.println("Both worker threads have finished.");
    }
}
