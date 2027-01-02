package dev.jpm.mcbuild;

import dev.jpm.api.log.Log;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Deletes what no build has used for {@link #KEPT}. The time a file was changed is when it was used last:
 * {@link Store#used} sets it.
 */
final class Unused {
    static final Duration KEPT = Duration.ofDays(14);

    /**
     * How old a file must be that belongs to no dependency, as it may belong to one that is being made by a version of
     * mc-build that knows no {@link Store#use}.
     */
    static final Duration LEFT_OVER = Duration.ofDays(1);

    private Unused() {
    }

    /**
     * Cleans both folders, unless another process is using them: then a later build does. It only warns when it cannot,
     * as what was built is fine.
     */
    static void delete() {
        try (AutoCloseable alone = Store.alone()) {
            if (alone == null) return;
            Instant now = Instant.now();
            long freed = inRoot(Store.root(), now) + inWork(Store.work(), now);
            if (freed >= 1 << 20)
                Log.step("Deleted",
                        (freed >> 20) + " MB of Minecraft that no build used for " + KEPT.toDays() + " days");
        } catch (Exception e) {
            Log.warn("Could not delete the Minecraft versions that are not used any more: " + e);
            Log.stackTrace(e);
        }
    }

    /**
     * Deletes the dependencies that are too old, then the files that none of the others has. Returns the bytes freed.
     */
    static long inRoot(Path root, Instant now) throws IOException {
        Path results = root.resolve("results");
        Set<Path> needed = new HashSet<>();
        long freed = 0;
        for (Path result : files(results)) {
            if (result.toString().endsWith(".json") && !olderThan(KEPT, result, now)) {
                String name = result.getFileName().toString().replaceFirst("\\.json$", ".gz");
                needed.add(root.resolve("production").resolve(name));
                for (Path jar : Result.parse(Files.readString(result)).in(root).jars()) {
                    needed.add(jar);
                    needed.add(Main.sourcesOf(jar));
                }
            } else if (olderThan(KEPT, result, now)) {
                freed += delete(result);
            }
        }
        for (Path file : files(root)) {
            if (!file.startsWith(results) && !needed.contains(file) && olderThan(LEFT_OVER, file, now))
                freed += delete(file);
        }
        deleteEmptyFolders(root);
        return freed;
    }

    /**
     * Deletes the downloads and steps in between that are too old. The files of one Maven artifact are kept or deleted
     * together, as only its jar is marked. Returns the bytes freed.
     */
    static long inWork(Path work, Instant now) throws IOException {
        Path maven = work.resolve("maven");
        Map<Path, Boolean> old = new HashMap<>();
        List<Path> files = files(work);
        for (Path file : files) {
            boolean own = olderThan(KEPT, file, now);
            old.merge(file.startsWith(maven) ? file.getParent() : file, own, Boolean::logicalAnd);
        }
        long freed = 0;
        for (Path file : files) {
            if (file.equals(Store.lock(work))) continue;
            if (old.get(file.startsWith(maven) ? file.getParent() : file)) freed += delete(file);
        }
        deleteEmptyFolders(work);
        return freed;
    }

    private static List<Path> files(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) return List.of();
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(f -> !Files.isDirectory(f)).toList();
        }
    }

    private static boolean olderThan(Duration age, Path file, Instant now) throws IOException {
        return Files.getLastModifiedTime(file).toInstant().isBefore(now.minus(age));
    }

    private static long delete(Path file) throws IOException {
        long size = Files.size(file);
        Files.delete(file);
        return size;
    }

    private static void deleteEmptyFolders(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) return;
        List<Path> folders;
        try (Stream<Path> all = Files.walk(folder)) {
            folders = all.filter(f -> Files.isDirectory(f) && !f.equals(folder))
                    .sorted(Comparator.reverseOrder())
                    .toList();
        }
        for (Path f : folders) {
            boolean empty;
            try (Stream<Path> in = Files.list(f)) {
                empty = in.findAny().isEmpty();
            }
            if (empty) Files.delete(f);
        }
    }
}
