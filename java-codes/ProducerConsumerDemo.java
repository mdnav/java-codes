import java.util.LinkedList;
import java.util.Queue;

public class ProducerConsumerDemo {

    private static class SharedBuffer {
        private final Queue<Integer> queue = new LinkedList<>();
        private final int capacity;

        SharedBuffer(int capacity) {
            if (capacity <= 0) {
                throw new IllegalArgumentException("Buffer capacity must be positive.");
            }
            this.capacity = capacity;
        }

        // Wait while the buffer is full, then add an item.
        public synchronized void produce(int item) throws InterruptedException {
            while (queue.size() == capacity) {
                System.out.println("Buffer full. Producer is waiting...");
                wait();
            }

            queue.add(item);
            System.out.println("Produced: " + item + " | Buffer: " + queue);
            notifyAll();
        }

        // Wait while the buffer is empty, then remove an item.
        public synchronized int consume() throws InterruptedException {
            while (queue.isEmpty()) {
                System.out.println("Buffer empty. Consumer is waiting...");
                wait();
            }

            int item = queue.remove();
            System.out.println("Consumed: " + item + " | Buffer: " + queue);
            notifyAll();
            return item;
        }
    }

    private static class Producer implements Runnable {
        private final SharedBuffer buffer;
        private final int itemCount;

        Producer(SharedBuffer buffer, int itemCount) {
            this.buffer = buffer;
            this.itemCount = itemCount;
        }

        @Override
        public void run() {
            try {
                for (int item = 1; item <= itemCount; item++) {
                    buffer.produce(item);
                    Thread.sleep(150);
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                System.out.println("Producer was interrupted.");
            }
        }
    }

    private static class Consumer implements Runnable {
        private final SharedBuffer buffer;
        private final int itemCount;

        Consumer(SharedBuffer buffer, int itemCount) {
            this.buffer = buffer;
            this.itemCount = itemCount;
        }

        @Override
        public void run() {
            try {
                for (int i = 0; i < itemCount; i++) {
                    buffer.consume();
                    Thread.sleep(300);
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                System.out.println("Consumer was interrupted.");
            }
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Producer-Consumer Problem ===");

        SharedBuffer buffer = new SharedBuffer(3);
        int totalItems = 8;

        Thread producerThread = new Thread(
                new Producer(buffer, totalItems), "Producer");
        Thread consumerThread = new Thread(
                new Consumer(buffer, totalItems), "Consumer");

        producerThread.start();
        consumerThread.start();

        try {
            producerThread.join();
            consumerThread.join();
        } catch (InterruptedException exception) {
            producerThread.interrupt();
            consumerThread.interrupt();
            Thread.currentThread().interrupt();
            System.out.println("Main thread was interrupted.");
            return;
        }

        System.out.println("Producer and consumer have finished.");
    }
}
