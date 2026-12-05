import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class ExecutorServiceDemo {

    // A Callable task returns a result after it finishes.
    private static class SquareTask implements Callable<Integer> {
        private final int number;

        SquareTask(int number) {
            this.number = number;
        }

        @Override
        public Integer call() {
            String threadName = Thread.currentThread().getName();
            System.out.println(threadName + " is calculating the square of " + number);
            return number * number;
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Java ExecutorService Demo ===");

        // A fixed thread pool reuses a limited number of worker threads.
        ExecutorService executor = Executors.newFixedThreadPool(3);
        List<Future<Integer>> results = new ArrayList<>();

        int[] numbers = {2, 4, 6, 8, 10};

        try {
            // Submit tasks to the executor and keep their Future results.
            for (int number : numbers) {
                results.add(executor.submit(new SquareTask(number)));
            }

            // Future.get() waits for the corresponding task and retrieves its result.
            System.out.println("\n--- Task Results ---");
            for (int i = 0; i < results.size(); i++) {
                int square = results.get(i).get();
                System.out.println(numbers[i] + " squared = " + square);
            }

        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            System.out.println("Main thread was interrupted while waiting for tasks.");

        } catch (ExecutionException exception) {
            System.out.println("A task failed: " + exception.getCause());

        } finally {
            // Stop accepting new tasks and allow submitted tasks to finish.
            executor.shutdown();

            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                    System.out.println("Executor forced to stop after timeout.");
                }
            } catch (InterruptedException exception) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
                System.out.println("Interrupted while shutting down the executor.");
            }
        }

        System.out.println("ExecutorService demo completed.");
    }
}
