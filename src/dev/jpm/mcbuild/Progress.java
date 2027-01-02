package dev.jpm.mcbuild;

import dev.jpm.api.log.Log;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shows what is being done while dependencies are made: in a line at the bottom of a terminal, and else, as in CI and
 * below jpm, which takes the output of {@code resolve}, in a line every few seconds.
 */
final class Progress implements AutoCloseable {
    private static final int SECONDS = 5;
    private static final int SHOWN = 3;
    private static final List<Part> RUNNING = new ArrayList<>();
    private static final AtomicBoolean OPEN = new AtomicBoolean();

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mc-build-progress");
        t.setDaemon(true);
        return t;
    });
    private final Log.Progress line;
    private final long started = System.nanoTime();
    private String last = "";

    /**
     * Something that is being done, until it is closed.
     */
    static final class Part implements AutoCloseable {
        private final String what;

        private Part(String what) {
            this.what = what;
        }

        @Override
        public void close() {
            synchronized (RUNNING) {
                RUNNING.remove(this);
            }
        }
    }

    /**
     * Shows progress until closed, or null when something else does already.
     *
     * @param versions how many dependencies there are to make
     */
    static Progress show(int versions) {
        return OPEN.compareAndSet(false, true) ? new Progress(versions) : null;
    }

    private Progress(int versions) {
        line = Log.progress("Preparing", versions == 1 ? "version" : "versions", versions);
        if (Log.interactive()) timer.scheduleAtFixedRate(() -> line.item(text()), 100, 100, TimeUnit.MILLISECONDS);
        else timer.scheduleAtFixedRate(this::print, SECONDS, SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Says that something takes a while, such as {@code remapping Minecraft 1.21.11}.
     */
    static Part of(String what) {
        Part part = new Part(what);
        synchronized (RUNNING) {
            RUNNING.add(part);
        }
        return part;
    }

    /**
     * Counts one dependency as done.
     */
    void advance() {
        line.advance();
    }

    /**
     * What is being done now, the longest first.
     */
    static String text() {
        List<String> parts;
        synchronized (RUNNING) {
            parts = RUNNING.stream().map(p -> p.what).distinct().toList();
        }
        if (parts.size() <= SHOWN) return String.join(", ", parts);
        return String.join(", ", parts.subList(0, SHOWN)) + " and " + (parts.size() - SHOWN) + " more";
    }

    private void print() {
        String now = text();
        if (now.isEmpty()) return;
        Log.step(now.equals(last) ? "Still" : "Now", now + " (" + time(started) + ")");
        last = now;
    }

    /**
     * How long it has been since {@code started}, in {@link System#nanoTime}.
     */
    static String time(long started) {
        Duration d = Duration.ofNanos(System.nanoTime() - started);
        return d.toMinutes() == 0 ? d.toSeconds() + "s" : d.toMinutes() + "m " + d.toSecondsPart() + "s";
    }

    @Override
    public void close() {
        timer.shutdownNow();
        line.close();
        OPEN.set(false);
    }
}
