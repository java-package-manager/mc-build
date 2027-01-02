package dev.jpm.mcbuild;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * Work done at the same time. What is started may wait for what was started before it; closing waits for all of it, so
 * that nothing is still writing files once a failure is reported.
 */
final class Parallel implements AutoCloseable {
    private static final Semaphore MEMORY =
            new Semaphore((int) Math.max(1, Runtime.getRuntime().maxMemory() / (1 << 30)));

    private final ExecutorService pool = Executors.newCachedThreadPool();

    /**
     * Something to do, or the result of something that was started.
     */
    interface Task<T> {
        T get() throws IOException;
    }

    /**
     * Something to do without a result.
     */
    interface Work {
        void run() throws IOException;
    }

    /**
     * Starts a task. The one returned waits for its result, and fails like it did.
     */
    <T> Task<T> start(Task<T> task) {
        Future<T> running = pool.submit(task::get);
        return () -> result(running);
    }

    /**
     * Does what holds a whole Minecraft in memory, of which only as many run at the same time as the heap has room for.
     * It must not wait for other tasks or files that need this too: those have to be there before. {@code what} says what
     * it does, for {@link Progress}.
     */
    static void inMemory(String what, Work work) throws IOException {
        MEMORY.acquireUninterruptibly();
        try (var ignored = Progress.of(what)) {
            work.run();
        } finally {
            MEMORY.release();
        }
    }

    private static <T> T result(Future<T> running) throws IOException {
        try {
            return running.get();
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case IOException io -> throw io;
                case RuntimeException runtime -> throw runtime;
                case Error error -> throw error;
                default -> throw new IllegalStateException(e.getCause());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    @Override
    public void close() {
        pool.close();
    }
}
