package dev.jpm.mcbuild;

import dev.jpm.api.archive.JarWriter;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Reads jars into memory and writes them so that the same content always gives the same bytes, which project.lock
 * relies on.
 */
final class Jars {
    /**
     * Where a jar names its annotation processors.
     */
    static final String PROCESSORS = "META-INF/services/javax.annotation.processing.Processor";

    private Jars() {
    }

    /**
     * The files of a jar whose names {@code wanted} accepts, by name.
     */
    static SortedMap<String, byte[]> read(Path jar, Predicate<String> wanted) throws IOException {
        SortedMap<String, byte[]> out = new TreeMap<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                var entry = entries.nextElement();
                if (entry.isDirectory() || !wanted.test(entry.getName())) continue;
                try (var in = zip.getInputStream(entry)) {
                    out.put(entry.getName(), in.readAllBytes());
                }
            }
        }
        return out;
    }

    /**
     * One file of a jar, or null when it has no such file.
     */
    static byte[] read(Path jar, String name) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entry = zip.getEntry(name);
            if (entry == null) return null;
            try (var in = zip.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
    }

    /**
     * Whether a jar has a file.
     */
    static boolean has(Path jar, String name) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getEntry(name) != null;
        }
    }

    /**
     * Writes files as a jar, the manifest first and the rest by name.
     */
    static void write(Path jar, SortedMap<String, byte[]> files) throws IOException {
        try (JarWriter out = new JarWriter(new BufferedOutputStream(Files.newOutputStream(jar)))) {
            byte[] manifest = files.get("META-INF/MANIFEST.MF");
            if (manifest != null) out.file("META-INF/MANIFEST.MF", manifest);
            for (Map.Entry<String, byte[]> e : files.entrySet())
                if (!e.getKey().equals("META-INF/MANIFEST.MF")) out.file(e.getKey(), e.getValue());
        }
    }

    /**
     * Writes a jar that only steps in between read: faster, and with bytes that depend on the JDK.
     */
    static void writeStep(Path jar, SortedMap<String, byte[]> files) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(jar)))) {
            out.setLevel(Deflater.BEST_SPEED);
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                out.putNextEntry(new ZipEntry(e.getKey()));
                out.write(e.getValue());
                out.closeEntry();
            }
        }
    }

    /**
     * Copies a jar, but not where it names its annotation processors.
     */
    static void copyWithoutProcessors(Path jar, Path target) throws IOException {
        write(target, read(jar, n -> !n.equals(PROCESSORS)));
    }

    /**
     * The names of the class files in jars.
     */
    static Set<String> classes(List<Path> jars) throws IOException {
        Set<String> out = new HashSet<>();
        for (Path jar : jars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                zip.stream().map(ZipEntry::getName).filter(Jars::isClass).forEach(out::add);
            }
        }
        return out;
    }

    static boolean isClass(String name) {
        return name.endsWith(".class");
    }

    /**
     * Whether a file only belongs to the jar it was in: its manifest and what signs it.
     */
    static boolean isJarMetadata(String name) {
        return name.equals("META-INF/MANIFEST.MF")
                || name.startsWith("META-INF/")
                        && (name.endsWith(".SF")
                                || name.endsWith(".RSA")
                                || name.endsWith(".DSA")
                                || name.endsWith(".EC"));
    }
}
