import java.util.concurrent.CountDownLatch;

public class DeadlockDemo {

    private static final Object LOCK_A = new Object();
    private static final Object LOCK_B = new Object();

    private static void demonstrateDeadlock() throws InterruptedException {
        System.out.println("--- Demonstrating a Deadlock ---");

        CountDownLatch bothHaveFirstLock = new CountDownLatch(2);

        Thread threadOne = new Thread(() -> {
            synchronized (LOCK_A) {
                System.out.println("Thread-1 acquired Lock A.");
                bothHaveFirstLock.countDown();
                try {
                    bothHaveFirstLock.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return;
                }

                System.out.println("Thread-1 is waiting for Lock B...");
                synchronized (LOCK_B) {
                    System.out.println("Thread-1 acquired Lock B.");
                }
            }
        }, "Thread-1");

        Thread threadTwo = new Thread(() -> {
            synchronized (LOCK_B) {
                System.out.println("Thread-2 acquired Lock B.");
                bothHaveFirstLock.countDown();
                try {
                    bothHaveFirstLock.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return;
                }

                System.out.println("Thread-2 is waiting for Lock A...");
                synchronized (LOCK_A) {
                    System.out.println("Thread-2 acquired Lock A.");
                }
            }
        }, "Thread-2");

        // Daemon threads let the demonstration process exit even though
        // these two threads remain blocked in the intentional deadlock.
        threadOne.setDaemon(true);
        threadTwo.setDaemon(true);
        threadOne.start();
        threadTwo.start();

        bothHaveFirstLock.await();
        Thread.sleep(300);

        if (threadOne.isAlive() && threadTwo.isAlive()) {
            System.out.println("Deadlock detected: each thread holds one lock");
            System.out.println("and is waiting for the lock held by the other.");
        } else {
            System.out.println("The threads completed before a deadlock formed.");
        }
    }

    // Prevention: always acquire shared locks in the same global order.
    private static void performWorkSafely(Object firstLock, Object secondLock,
                                          String threadName) {
        synchronized (firstLock) {
            synchronized (secondLock) {
                System.out.println(threadName + " acquired both locks safely.");
            }
        }
    }

    private static void demonstratePrevention() throws InterruptedException {
        System.out.println("\n--- Preventing Deadlocks with Lock Ordering ---");

        Object firstLock = new Object();
        Object secondLock = new Object();

        Thread threadOne = new Thread(
                () -> performWorkSafely(firstLock, secondLock, "Safe-Thread-1"));
        Thread threadTwo = new Thread(
                () -> performWorkSafely(firstLock, secondLock, "Safe-Thread-2"));

        threadOne.start();
        threadTwo.start();

        threadOne.join();
        threadTwo.join();

        System.out.println("Both safe threads completed without deadlock.");
    }

    public static void main(String[] args) {
        System.out.println("=== Java Deadlock Demonstration ===");

        try {
            demonstrateDeadlock();
            demonstratePrevention();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.out.println("Main thread was interrupted.");
        }

        System.out.println("\nDeadlock demonstration completed.");
    }
}
