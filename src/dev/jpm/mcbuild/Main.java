package dev.jpm.mcbuild;

import dev.jpm.api.client.JpmError;
import dev.jpm.api.log.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * mc-build, the jpm extension that provides Minecraft: {@code resolve} makes an {@code ext:mc-build/...} dependency for
 * jpm, {@code prepare} makes all of a project's ahead, and {@code package} makes the mods
 * and plugins of a build loadable by their platforms.
 */
public final class Main {
    static final String PREFIX = "ext:mc-build/";
    private static final String FABRIC = "fabric";
    private static final String VINEFLOWER = "org.vineflower:vineflower:1.12.0";

    private Main() {
    }

    /**
     * Runs one of the commands and exits with its code.
     *
     * @param args the command, then its arguments
     */
    public static void main(String[] args) {
        int code = 0;
        try (OutputStream stdout = Log.claimStdout()) {
            run(args, stdout);
        } catch (McBuildException | JpmError e) {
            Log.error(e.getMessage());
            Log.stackTrace(e);
            code = 1;
        } catch (IOException | RuntimeException e) {
            Log.error("mc-build failed: " + e);
            Log.stackTrace(e);
            code = 70;
        }
        System.exit(code);
    }

    private static void run(String[] args, OutputStream stdout) throws IOException {
        String command = args.length == 0 ? "" : args[0];
        switch (command) {
            case "resolve" -> {
                if (args.length < 2) throw new McBuildException("resolve needs a name and a version");
                using(() -> {
                    Result result = resolve(args[1], args.length > 2 ? args[2] : "");
                    stdout.write(result.json(sources(result)).getBytes(StandardCharsets.UTF_8));
                });
            }
            case "prepare" -> {
                using(() -> prepare(projectDir(), jobs(Arrays.asList(args).subList(1, args.length))));
                Unused.delete();
            }
            case "package" -> {
                using(() -> Packaging.finish(projectDir()));
                Unused.delete();
            }
            default -> throw new McBuildException("mc-build has no command \"" + command + "\"");
        }
    }

    private static void using(Parallel.Work work) throws IOException {
        try (AutoCloseable ignored = Store.use()) {
            work.run();
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static Path projectDir() {
        String dir = System.getenv("JPM_PROJECT_DIR");
        return Path.of(dir == null || dir.isBlank() ? "." : dir).toAbsolutePath().normalize();
    }

    /**
     * What a dependency is made of: answers for exact versions are remembered, as jpm asks on every build.
     */
    static Result resolve(String name, String spec) throws IOException {
        Request request = Request.parse(name, spec);
        Path known = Store.result(name, request.spec());
        if (request.exact() && Files.isRegularFile(known)) {
            Result r = Result.parse(Files.readString(known)).in(Store.root());
            if (r.exists()) {
                Store.used(known);
                return r;
            }
            Files.delete(known);
        }
        long started = System.nanoTime();
        Log.step("Preparing", name + " " + request.spec());
        Result made;
        try (Progress progress = Progress.show(1)) {
            made = kept(make(request));
            Production.of(Request.parse(name, made.version()));
            if (progress != null) progress.advance();
        }
        Path answer = Store.result(name, made.version());
        Files.createDirectories(answer.getParent());
        Files.writeString(answer, made.relativeTo(Store.root()).json(null));
        Log.step("Prepared", name + " in " + Progress.time(started));
        return made;
    }

    /**
     * The same with all jars in {@link Store#root}, and without the annotation processors that some libraries bring,
     * such as Mixin's, which jpm would run on every project: it needs names that a project here does not have, and
     * fails without them.
     */
    private static Result kept(Result made) throws IOException {
        List<Path> jars = new ArrayList<>();
        try (Parallel parallel = new Parallel()) {
            List<Parallel.Task<Path>> copies = made.jars().stream().map(j -> parallel.start(() -> kept(j))).toList();
            for (Parallel.Task<Path> copy : copies) jars.add(copy.get());
        }
        return new Result(made.version(), jars);
    }

    private static Path kept(Path jar) throws IOException {
        if (jar.startsWith(Store.root())) return jar;
        String path = "libraries/" + Store.key(Store.hash(jar, "SHA-256")) + "/" + jar.getFileName();
        return Store.once(path, out -> {
            if (Jars.has(jar, Jars.PROCESSORS)) Jars.copyWithoutProcessors(jar, out);
            else Files.copy(jar, out);
        });
    }

    private static Result make(Request request) throws IOException {
        return switch (request.platform()) {
            case FABRIC -> Fabric.fabric(request);
            case "minecraft" -> Fabric.vanilla(request);
            case "forge", "neoforge" -> Forge.of(request).make();
            default -> {
                if (Paper.provides(request.platform())) yield Paper.make(request);
                throw new McBuildException("mc-build has no \"" + request.platform()
                        + "\": it has fabric, forge, neoforge, paper, folia, purpur and minecraft");
            }
        };
    }

    /**
     * The game's decompiled sources for IDEs, when {@code MC_BUILD_SOURCES} is set, as making them takes minutes.
     */
    private static Path sources(Result result) {
        Path game = result.jars().getFirst();
        Path target = sourcesOf(game);
        if (Files.isRegularFile(target)) return target;
        if (System.getenv("MC_BUILD_SOURCES") == null) return null;
        Log.step("Decompiling", game.getFileName().toString());
        return Store.once(Store.root().relativize(target).toString(), out -> {
            List<String> args = new ArrayList<>(List.of("--log-level=error", "--decompile-generics=true"));
            for (Path library : result.jars().subList(1, result.jars().size())) args.add("-e=" + library);
            args.add(game.toString());
            args.add(out.toString());
            Path vineflower = new Maven(List.of(Maven.CENTRAL)).file(VINEFLOWER);
            Tool.run("Decompiling " + game.getFileName(), List.of(vineflower), null, List.of("-Xmx4g"), args,
                    out.getParent());
        });
    }

    /**
     * Where the decompiled sources of a game's jar are, when they are made.
     */
    static Path sourcesOf(Path game) {
        return game.resolveSibling(game.getFileName().toString().replaceFirst("\\.jar$", "-sources.jar"));
    }

    private static int jobs(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            String value = a.startsWith("--jobs=")
                    ? a.substring(7)
                    : a.equals("--jobs") && i + 1 < args.size() ? args.get(i + 1) : null;
            if (value == null) continue;
            if (!value.matches("[1-9]\\d?")) throw new McBuildException("--jobs needs a number from 1 to 99");
            return Integer.parseInt(value);
        }
        return 4;
    }

    /**
     * Makes what the manifests of a project name, without asking jpm about the project, which would make it one by one.
     */
    private static void prepare(Path project, int jobs) throws IOException {
        Map<List<String>, Modules.Use> wanted = new LinkedHashMap<>();
        for (Modules.Use use : Modules.uses(project)) wanted.putIfAbsent(List.of(use.name(), use.version()), use);
        List<String> failures = new ArrayList<>();
        try (Progress progress = Progress.show(wanted.size()); var pool = Executors.newFixedThreadPool(jobs)) {
            Map<Modules.Use, Future<Result>> running = new LinkedHashMap<>();
            for (Modules.Use use : wanted.values()) {
                running.put(use, pool.submit(() -> {
                    Result made = resolve(use.name(), use.version());
                    if (progress != null) progress.advance();
                    return made;
                }));
            }
            for (Map.Entry<Modules.Use, Future<Result>> r : running.entrySet()) {
                try {
                    r.getValue().get();
                } catch (ExecutionException e) {
                    Log.debug(Log.stackTraceText(e.getCause()));
                    failures.add(r.getKey().name() + ": " + e.getCause().getMessage());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new McBuildException("interrupted");
                }
            }
        }
        if (!failures.isEmpty()) throw new McBuildException(String.join("\n", failures));
        Log.step("Prepared", wanted.size() + " of " + wanted.size());
    }
}
