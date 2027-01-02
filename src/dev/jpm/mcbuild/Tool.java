package dev.jpm.mcbuild;

import dev.jpm.api.log.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Programs the platforms publish to make their jars with, run on the JDK mc-build runs on.
 */
final class Tool {
    private static final int SHOWN = 30;

    private Tool() {
    }

    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    /**
     * Runs a jar, or a class with a classpath when {@code mainClass} is given, and fails when the program does, with the
     * end of what it printed.
     */
    static void run(
            String what,
            List<Path> classpath,
            String mainClass,
            List<String> jvmArgs,
            List<String> args,
            Path dir
    ) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(java());
        command.addAll(jvmArgs);
        if (mainClass == null) {
            command.add("-jar");
            command.add(classpath.getFirst().toString());
        } else {
            command.add("-cp");
            command.add(String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList()));
            command.add(mainClass);
        }
        command.addAll(args);
        Log.debug(String.join(" ", command));
        Path log = Files.createTempFile("mc-build", ".log");
        try (var ignored = Progress.of(what)) {
            Process process = new ProcessBuilder(command)
                    .directory(dir.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            process.getOutputStream().close();
            int code = process.waitFor();
            if (code == 0) return;
            List<String> lines = new String(Files.readAllBytes(log)).lines().toList();
            String end = String.join("\n", lines.subList(Math.max(0, lines.size() - SHOWN), lines.size()));
            throw new McBuildException(what + " failed (exit " + code + "):\n" + end);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } finally {
            Files.deleteIfExists(log);
        }
    }
}
