package life.spf;

import java.util.concurrent.Semaphore;

/** Shared admission control for individual delegates and team members. */
final class ChildWorkers implements AutoCloseable {
    private static final Semaphore SLOTS = new Semaphore(3, true);

    static ChildWorkers acquire() throws InterruptedException {
        SLOTS.acquire();
        return new ChildWorkers();
    }

    private ChildWorkers() { }

    public void close() {
        SLOTS.release();
    }
}
