package dev.jpm.mcbuild;

import dev.jpm.api.log.Log;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The files mc-build keeps: in {@link #root} what builds use, and in {@link #work} what that is made
 * from. Each is made once: under a lock, so that several jpm processes
 * can ask for the same one, and next to its final place, so that one that was interrupted is never taken for complete.
 */
final class Store {
    /**
     * Part of every key of what is made here, and to be raised when mc-build makes other bytes from the same inputs.
     */
    static final String FORMAT = "1";

    private static final Map<Path, Object> LOCKS = new ConcurrentHashMap<>();

    private Store() {
    }

    /**
     * Writes a file.
     */
    interface Producer {
        void write(Path target) throws IOException;
    }

    /**
     * The folder of what builds use: the one jpm gives the extension to cache in, which CI keeps.
     */
    static Path root() {
        return Path.of(System.getenv("JPM_EXTENSION_CACHE"));
    }

    /**
     * The folder of downloads and steps in between, which nothing needs once a dependency is made.
     */
    static Path work() {
        String home = System.getenv("JPM_HOME");
        Path base = home == null || home.isBlank() ? Path.of(System.getProperty("user.home"), ".jpm") : Path.of(home);
        return base.toAbsolutePath().resolve("mc-build-work");
    }

    /**
     * Whether jpm said not to use the network.
     */
    static boolean offline() {
        return System.getenv("JPM_OFFLINE") != null;
    }

    /**
     * The file that says what a dependency with an exact version is made of.
     */
    static Path result(String name, String spec) {
        return root().resolve("results").resolve(name + "-" + key(name, spec) + ".json");
    }

    /**
     * Marks a file as used now, which keeps {@link Unused} from deleting it.
     */
    static Path used(Path file) {
        try {
            Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
        } catch (IOException e) {
            Log.debug("could not mark " + file + " as used: " + e);
        }
        return file;
    }

    /**
     * Keeps others from deleting files until it is closed. A process may only have one.
     */
    static AutoCloseable use() throws IOException {
        FileChannel channel = lockFile();
        channel.lock(0, Long.MAX_VALUE, true);
        return channel;
    }

    /**
     * Keeps others from using files until it is closed, or null when one does already.
     */
    static AutoCloseable alone() throws IOException {
        FileChannel channel = lockFile();
        FileLock lock = channel.tryLock();
        if (lock != null) return channel;
        channel.close();
        return null;
    }

    static Path lock(Path work) {
        return work.resolve("in-use.lock");
    }

    private static FileChannel lockFile() throws IOException {
        Path lock = lock(Files.createDirectories(work()));
        return FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    }

    /**
     * The file {@code path} below {@link #root}, made by {@code producer} when it is not there yet.
     */
    static Path once(String path, Producer producer) {
        return once(root().resolve(path), producer);
    }

    /**
     * The file {@code path} below {@link #work}, made by {@code producer} when it is not there yet.
     */
    static Path step(String path, Producer producer) {
        Path file = work().resolve(path);
        return Files.exists(file) ? used(file) : once(file, producer);
    }

    private static Path once(Path target, Producer producer) {
        if (Files.exists(target)) return target;
        synchronized (LOCKS.computeIfAbsent(target, p -> new Object())) {
            try {
                Files.createDirectories(target.getParent());
                Path lock = target.resolveSibling(target.getFileName() + ".lock");
                try (FileChannel channel =
                                FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                        var held = channel.lock()) {
                    if (Files.exists(target) || !held.isValid()) return target;
                    Path part = Files.createTempDirectory(target.getParent(), ".part");
                    try {
                        Path file = part.resolve(target.getFileName());
                        producer.write(file);
                        move(file, target);
                    } finally {
                        delete(part);
                    }
                }
                Files.deleteIfExists(lock);
            } catch (IOException e) {
                throw new McBuildException("Could not make " + target + ": " + e.getMessage(), e);
            }
        }
        return target;
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Deletes a folder with everything in it.
     */
    static void delete(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var files = Files.walk(dir)) {
            for (Path f : files.sorted((a, b) -> b.compareTo(a)).toList()) Files.deleteIfExists(f);
        }
    }

    /**
     * A short key for what something is made from, with {@link #FORMAT}.
     */
    static String key(Object... inputs) {
        MessageDigest digest = digest("SHA-256");
        digest.update(FORMAT.getBytes(StandardCharsets.UTF_8));
        for (Object input : inputs) {
            digest.update((byte) 0);
            digest.update(String.valueOf(input).getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(digest.digest()).substring(0, 16);
    }

    /**
     * The checksum of a file, in lower case hex.
     */
    static String hash(Path file, String algorithm) throws IOException {
        MessageDigest digest = digest(algorithm);
        try (var in = Files.newInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
