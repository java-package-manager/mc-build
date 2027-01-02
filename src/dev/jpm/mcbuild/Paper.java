package dev.jpm.mcbuild;

import net.fabricmc.mappingio.MappingReader;
import net.fabricmc.mappingio.tree.MemoryMappingTree;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.stream.Stream;

/**
 * Paper and its forks. A dev bundle holds a paperclip that patches Mojang's server into the platform's in Mojang's
 * names, which is run without starting the server, and names the libraries.
 */
final class Paper {
    /**
     * A server that publishes dev bundles, and where.
     */
    private record Fork(String ga, String repository) {
    }

    private static final Map<String, Fork> FORKS = Map.of(
            "paper", new Fork("io.papermc.paper:dev-bundle", Maven.PAPER),
            "folia", new Fork("dev.folia:dev-bundle", Maven.PAPER),
            "purpur", new Fork("org.purpurmc.purpur:dev-bundle", "https://repo.purpurmc.org/snapshots/")
    );

    /**
     * What dev bundles list next to their libraries, whose own libraries are read instead.
     */
    private static final String MACHE = "io.papermc:mache";

    private Paper() {
    }

    static boolean provides(String platform) {
        return FORKS.containsKey(platform);
    }

    static Result make(Request r) throws IOException {
        r.allowExtras();
        Fork fork = FORKS.get(r.platform());
        String version = version(r, fork);
        String coordinates = fork.ga() + ":" + version;
        List<String> repositories = new ArrayList<>(List.of(fork.repository(), Maven.PAPER, Maven.CENTRAL));
        repositories.addAll(r.repositories());
        Maven maven = new Maven(repositories);
        Path bundle = maven.file(coordinates + "@zip");
        Map<String, Object> config = Json.parse(new String(Jars.read(bundle, "config.json"), StandardCharsets.UTF_8));
        Map<String, Object> build = Json.object(config, "buildData");
        String minecraft = Json.string(config, "minecraftVersion");
        if (!minecraft.equals(r.minecraft()))
            throw new McBuildException(coordinates + " is for Minecraft " + minecraft + ", not " + r.minecraft());

        List<String> more = new ArrayList<>(Json.strings(config, "libraryRepositories"));
        more.addAll(Json.strings(build, "libraryRepositories"));
        Maven all = maven.with(more.stream().map(u -> u.endsWith("/") ? u : u + "/").toList());
        Map<String, String> pins = new LinkedHashMap<>(r.extras());
        String name = r.platform() + "-" + minecraft;
        String clip = Json.string(config, "mojangMappedPaperclipFile");
        String paperclip = clip != null ? clip : Json.string(build, "mojangMappedPaperclipFile");
        try (Parallel parallel = new Parallel()) {
            var resolved =
                    parallel.start(() -> all.resolve(dependencies(all, coordinates, config, pins, parallel), pins));
            var game = parallel.start(() -> Store.once(name + "/" + Store.key(coordinates) + "/" + name + ".jar",
                    target -> {
                        Path patched = patch(coordinates, Jars.read(bundle, paperclip), minecraft, target.getParent());
                        Jars.write(target, game(patched, resolved.get()));
                    }));
            List<Path> jars = new ArrayList<>(List.of(game.get()));
            Set<String> own = Jars.classes(List.of(game.get()));
            Map<String, String> exact = new LinkedHashMap<>(pins);
            for (Maven.Resolved l : resolved.get()) {
                if (Collections.disjoint(own, Jars.classes(List.of(l.file())))) jars.add(l.file());
                if (l.snapshot() == null) continue;
                int at = l.snapshot().indexOf('@');
                exact.putIfAbsent(l.snapshot().substring(0, at), l.snapshot().substring(at + 1));
            }
            return new Result(r.with(version, exact).spec(), jars);
        }
    }

    private static SortedMap<String, byte[]> game(Path patched, List<Maven.Resolved> libraries) throws IOException {
        SortedMap<String, byte[]> files = Jars.read(patched, n -> !Jars.isJarMetadata(n));
        for (Maven.Resolved library : libraries) merge(files, library.file());
        byte[] manifest = Jars.read(patched, "META-INF/MANIFEST.MF");
        if (manifest != null) files.put("META-INF/MANIFEST.MF", manifest);
        files.remove(Jars.PROCESSORS);
        return files;
    }

    private static List<Maven.Dep> dependencies(
            Maven maven,
            String coordinates,
            Map<String, Object> config,
            Map<String, String> pins,
            Parallel parallel
    ) throws IOException {
        Map<String, Object> build = Json.object(config, "buildData");
        List<Maven.Dep> deps = new ArrayList<>();
        for (String api : List.of("apiCoordinates", "mojangApiCoordinates"))
            if (Json.string(config, api) != null) deps.add(new Maven.Dep(Json.string(config, api), true));
        deps.add(new Maven.Dep(Maven.JSR305, false));
        for (String list : List.of("libraryDependencies", "compileDependencies"))
            for (String l : Json.strings(build, list)) deps.add(new Maven.Dep(l, true));
        List<Parallel.Task<List<Maven.Dep>>> servers = new ArrayList<>();
        for (String mache : Json.strings(Json.object(config, "mache"), "coordinates"))
            for (String server : List.of(coordinates, mache))
                servers.add(parallel.start(() -> serverDependencies(maven, server, pins)));
        for (Parallel.Task<List<Maven.Dep>> server : servers) deps.addAll(server.get());
        return deps;
    }

    /**
     * The libraries that newer dev bundles, and the mache with Minecraft's own, only name in their Gradle metadata.
     */
    private static List<Maven.Dep> serverDependencies(Maven maven, String coordinates, Map<String, String> pins)
            throws IOException {
        Map<String, Object> module = Json.parse(Files.readString(maven.file(coordinates + "@module")));
        List<Maven.Dep> out = new ArrayList<>();
        for (Object variant : Json.list(module, "variants")) {
            if (!"serverRuntimeClasspath".equals(Json.string(variant, "name"))) continue;
            List<?> dependencies = Json.list(variant, "dependencies");
            Map<String, String> managed = new LinkedHashMap<>();
            for (Object d : dependencies) {
                String v = version(d);
                String ga = Json.string(d, "group") + ":" + Json.string(d, "module");
                if (v == null || ga.equals(MACHE)) continue;
                boolean bom = Json.object(d, "attributes").containsKey("org.gradle.category");
                if (bom || ga.endsWith("-api"))
                    maven.managed(ga + ":" + pins.getOrDefault(ga, v)).forEach(managed::putIfAbsent);
            }
            for (Object d : dependencies) {
                String ga = Json.string(d, "group") + ":" + Json.string(d, "module");
                if (ga.equals(MACHE) || Json.object(d, "attributes").containsKey("org.gradle.category")) continue;
                String v = version(d) == null ? managed.get(ga) : version(d);
                if (v == null) throw new McBuildException(coordinates + " names no version of " + ga);
                String classifier =
                        Json.string(Json.object(Json.object(d, "thirdPartyCompatibility"), "artifactSelector"),
                                "classifier");
                boolean alone = Json.list(d, "excludes").stream().anyMatch(e -> "*".equals(Json.string(e, "module")));
                out.add(new Maven.Dep(ga + ":" + v + (classifier == null ? "" : ":" + classifier), !alone));
            }
        }
        return out;
    }

    /**
     * Makes the server's files and those of a library disjoint. Paper replaces classes of libraries, such as
     * Brigadier's, and before 1.18 its jar held all of them: a library that is the same in there leaves it, while one
     * that Paper changed becomes part of it, so that no class is there twice.
     */
    private static void merge(SortedMap<String, byte[]> files, Path library) throws IOException {
        SortedMap<String, byte[]> theirs = Jars.read(library, n -> !Jars.isJarMetadata(n));
        List<String> shared = theirs.keySet().stream().filter(n -> Jars.isClass(n) && files.containsKey(n)).toList();
        if (shared.isEmpty()) return;
        boolean unchanged = shared.stream()
                .allMatch(n -> n.endsWith("package-info.class") || Arrays.equals(files.get(n), theirs.get(n)));
        if (unchanged) {
            shared.forEach(files.keySet()::remove);
            return;
        }
        theirs.forEach((name, bytes) -> {
            if (name.startsWith("META-INF/versions/") || name.endsWith("module-info.class")) return;
            files.merge(name, bytes,
                    (mine, other) -> name.startsWith("META-INF/services/") ? joined(mine, other) : mine);
        });
    }

    private static byte[] joined(byte[] a, byte[] b) {
        String x = new String(a, StandardCharsets.UTF_8), y = new String(b, StandardCharsets.UTF_8);
        return x.contains(y.strip()) ? a : (x.stripTrailing() + "\n" + y).getBytes(StandardCharsets.UTF_8);
    }

    private static String version(Object dependency) {
        Map<String, Object> version = Json.object(dependency, "version");
        String strictly = Json.string(version, "strictly");
        return strictly == null ? Json.string(version, "requires") : strictly;
    }

    /**
     * The exact version of a dev bundle for the newest, a {@code -SNAPSHOT}, or a build's number.
     */
    private static String version(Request r, Fork fork) {
        String snapshot = r.minecraft() + "-R0.1-SNAPSHOT", v = r.version();
        if (v.endsWith("-SNAPSHOT")) return Maven.snapshot(fork.repository(), fork.ga(), v);
        boolean number = v.matches("\\d+");
        if (!r.latest() && !number) return v;
        List<String> all = Maven.versions(fork.repository(), fork.ga());
        if (r.latest() && all.contains(snapshot)) return Maven.snapshot(fork.repository(), fork.ga(), snapshot);
        String prefix = r.minecraft() + ".build.";
        return all.stream()
                .filter(x -> x.startsWith(prefix))
                .filter(x -> r.latest() || x.substring(prefix.length()).split("-")[0].equals(v))
                .max((a, b) -> Forge.compare(a.substring(prefix.length()), b.substring(prefix.length())))
                .orElseThrow(() -> new McBuildException("There is no dev bundle " + fork.ga() + " " + v
                        + " for Minecraft " + r.minecraft()));
    }

    private static Path patch(String what, byte[] paperclip, String minecraft, Path parent) throws IOException {
        Path dir = Files.createDirectories(parent.resolve("paperclip"));
        Path jar = dir.resolve("paperclip.jar");
        Files.write(jar, paperclip);
        Path cache = Files.createDirectories(dir.resolve("cache"));
        Files.copy(Mojang.version(minecraft).file("server"), cache.resolve("mojang_" + minecraft + ".jar"));
        Tool.run(what + ": patching", List.of(jar), null, List.of("-Dpaperclip.patchonly=true"), List.of(), dir);
        try (Stream<Path> old = Files.list(cache)) {
            var patched = old.filter(f -> f.getFileName().toString().startsWith("patched")).findFirst();
            if (patched.isPresent()) return patched.get();
        }
        try (Stream<Path> versions = Files.walk(dir.resolve("versions"))) {
            return versions.filter(f -> f.toString().endsWith(".jar"))
                    .findFirst()
                    .orElseThrow(() -> new McBuildException(what + ": paperclip made no server"));
        }
    }

    /**
     * Paper ran with Spigot's names before 1.20.5. Since then it runs with Mojang's, but takes a plugin for one with
     * Spigot's when its manifest says nothing.
     */
    static Production production(Request request) throws IOException {
        String namespace = "paperweight-mappings-namespace";
        if (Forge.compare(request.minecraft(), "1.20.5") >= 0)
            return new Production(null, Map.of(namespace, "mojang"), false);
        Fork fork = FORKS.get(request.platform());
        Path bundle =
                new Maven(List.of(fork.repository(), Maven.PAPER)).file(fork.ga() + ":" + request.version() + "@zip");
        Map<String, Object> config = Json.parse(new String(Jars.read(bundle, "config.json"), StandardCharsets.UTF_8));
        byte[] names = Jars.read(bundle, Json.string(Json.object(config, "buildData"), "reobfMappingsFile"));
        MemoryMappingTree tree = new MemoryMappingTree();
        MappingReader.read(new StringReader(new String(names, StandardCharsets.UTF_8)), tree);
        return new Production(
                Mappings.provider(tree, tree.getSrcNamespace(), "spigot"),
                Map.of(namespace, "spigot"),
                false
        );
    }
}
