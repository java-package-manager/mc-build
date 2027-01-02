package dev.jpm.mcbuild;

import dev.jpm.api.json.Jsonc;
import net.fabricmc.mappingio.tree.MappingTree;
import net.fabricmc.mappingio.tree.MemoryMappingTree;
import net.fabricmc.stitch.merge.JarMerger;
import net.fabricmc.tinyremapper.InputTag;
import net.fabricmc.tinyremapper.TinyRemapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Fabric, and Minecraft without a loader. Client and server are merged, and remapped from Mojang's obfuscated names to
 * its own or Yarn's. Mods are published in intermediary names, so they are remapped too, and what they change about
 * Minecraft for those that depend on them (access wideners, added interfaces) is applied to it.
 */
final class Fabric {
    private static final String LOADER = "net.fabricmc:fabric-loader";
    private static final String API = "fabric-api";
    private static final String YARN = "yarn";
    private static final String ENVIRONMENT = "Lnet/fabricmc/api/Env";
    private static final String MODRINTH = "https://api.modrinth.com/maven/";

    private final Request request;
    private final Mojang minecraft;
    private final boolean obfuscated;
    private final Maven maven;
    private MemoryMappingTree tree;

    private Fabric(Request request) throws IOException {
        this.request = request;
        this.minecraft = Mojang.version(request.minecraft());
        this.obfuscated = minecraft.obfuscated();
        List<String> repositories = new ArrayList<>(List.of(Maven.FABRIC, Maven.MOJANG, Maven.CENTRAL));
        if (request.packages().keySet().stream().anyMatch(k -> k.startsWith("maven.modrinth:")))
            repositories.add(MODRINTH);
        repositories.addAll(request.repositories());
        this.maven = new Maven(repositories);
        if (obfuscated && !minecraft.has("client_mappings") && !request.extras().containsKey(YARN)) {
            throw new McBuildException("Mojang publishes no names for Minecraft " + minecraft.version
                    + ": add Yarn's, with yarn@<version> or yarn@latest");
        }
    }

    /**
     * The Minecraft of a request with exact versions.
     */
    static Fabric of(Request request) throws IOException {
        return new Fabric(request);
    }

    /**
     * Fabric's loader and Minecraft: {@code <loader> [fabric-api@<version>] [yarn@<version>] [group:artifact@<version>]}.
     */
    static Result fabric(Request r) throws IOException {
        r.allowExtras(API, YARN);
        String loader = r.latest() ? newest(LOADER, "") : r.version();
        Map<String, String> extras = new LinkedHashMap<>(r.extras());
        extras.computeIfPresent(API, (k, v) -> v.equals(Request.LATEST) ? newestApi(r.minecraft()) : v);
        pinYarn(extras, r.minecraft());
        requireExact(extras);
        return new Fabric(r.with(loader, extras)).make(loader);
    }

    /**
     * Minecraft alone, client and server: the version is the Minecraft version again, or {@code *}.
     */
    static Result vanilla(Request r) throws IOException {
        r.allowExtras(YARN);
        Map<String, String> extras = new LinkedHashMap<>(r.extras());
        pinYarn(extras, r.minecraft());
        requireExact(extras);
        if (!r.latest() && !r.version().equals(r.minecraft()))
            throw new McBuildException("The version of minecraft-" + r.minecraft() + " is \"" + r.minecraft() + "\"");
        return new Fabric(r.with(r.minecraft(), extras)).make(null);
    }

    private static void pinYarn(Map<String, String> extras, String minecraft) {
        extras.computeIfPresent(
                YARN,
                (k, v) -> v.equals(Request.LATEST) ? newest("net.fabricmc:yarn", minecraft + "+build.") : v
        );
    }

    private static void requireExact(Map<String, String> extras) {
        extras.forEach((k, v) -> {
            if (v.equals(Request.LATEST)) throw new McBuildException(k + " needs an exact version, not " + v);
        });
    }

    private static String newest(String ga, String prefix) {
        List<String> all = Maven.versions(Maven.FABRIC, ga).stream().filter(v -> v.startsWith(prefix)).toList();
        return Forge.newest(all, prefix).orElseThrow(() -> new McBuildException("There is no " + ga + " " + prefix));
    }

    private static String newestApi(String minecraft) {
        String url =
                "https://api.modrinth.com/v2/project/fabric-api/version?game_versions=%5B%22" + minecraft + "%22%5D";
        List<?> versions = (List<?>) Jsonc.parse(Net.text(url));
        return versions.stream()
                .map(v -> Json.string(v, "version_number"))
                .findFirst()
                .orElseThrow(() -> new McBuildException("There is no Fabric API for " + minecraft));
    }

    private Result make(String loader) throws IOException {
        String name = request.platform() + "-" + request.minecraft();
        String folder = name + "/" + Store.key(minecraft.version, loader != null, request.extras());
        String file = "/minecraft-" + minecraft.version + (loader == null ? "" : "-fabric") + ".jar";
        try (Parallel parallel = new Parallel()) {
            var resources = parallel.start(minecraft::resources);
            var libraries = parallel.start(() -> libraries(loader));
            var outlines = parallel.start(() -> obfuscated ? Mappings.outlines(libraries.get()) : List.<Path>of());
            var resolved = parallel.start(this::resolveMods);
            var mods = parallel.start(() -> mods(resolved.get(), libraries.get()));
            var game = parallel.start(() -> Store.once(folder + file, target -> {
                parallel.start(this::merged);
                if (obfuscated) parallel.start(this::tree);
                List<Path> own = libraries.get(), classpath = outlines.get(), changing = mods.get();
                merged();
                if (obfuscated) tree();
                Parallel.inMemory(
                        "remapping Minecraft " + minecraft.version,
                        () -> Jars.write(target, game(own, classpath, changing, loader != null))
                );
            }));
            var remapped = parallel.start(
                    () -> obfuscated ? remapMods(mods.get(), libraries.get(), outlines.get(), folder) : mods.get()
            );
            if (loader != null) parallel.start(() -> Production.of(request, this::production));
            List<Path> jars = new ArrayList<>(List.of(game.get()));
            jars.addAll(remapped.get());
            jars.addAll(libraries.get());
            jars.add(resources.get());
            return new Result(request.spec(), jars);
        }
    }

    private List<Path> libraries(String loader) throws IOException {
        List<Maven.Dep> deps = new ArrayList<>();
        for (String l : minecraft.libraries()) deps.add(new Maven.Dep(l, false));
        deps.add(new Maven.Dep(Maven.JSR305, false));
        if (loader != null) {
            deps.add(new Maven.Dep(LOADER + ":" + loader, true));
            for (String l : loaderLibraries(loader)) deps.add(new Maven.Dep(l, false));
        }
        return maven.resolve(deps, Map.of()).stream().map(Maven.Resolved::file).toList();
    }

    private List<String> loaderLibraries(String loader) throws IOException {
        byte[] installer = Jars.read(maven.file(LOADER + ":" + loader), "fabric-installer.json");
        List<String> out = new ArrayList<>();
        if (installer == null) return out;
        Map<String, Object> sides = Json.object(Json.parse(new String(installer, StandardCharsets.UTF_8)), "libraries");
        for (String side : List.of("common", "client", "server"))
            for (Object l : Json.list(sides, side)) out.add(Json.string(l, "name"));
        return out;
    }

    /**
     * The mods named in the version, with everything they depend on.
     */
    private List<Maven.Resolved> resolveMods() {
        List<Maven.Dep> deps = new ArrayList<>();
        String api = request.extras().get(API);
        if (api != null) deps.add(new Maven.Dep("net.fabricmc.fabric-api:fabric-api:" + api, true));
        request.packages().forEach((k, v) -> deps.add(new Maven.Dep(k + ":" + v, true)));
        return deps.isEmpty() ? List.of() : maven.resolve(deps, Map.of());
    }

    /**
     * Those of {@code resolved} that are mods, but none of {@code libraries}.
     */
    private static List<Path> mods(List<Maven.Resolved> resolved, List<Path> libraries) throws IOException {
        List<Path> out = new ArrayList<>();
        for (Maven.Resolved mod : resolved) {
            if (mod.id().equals(LOADER) || libraries.contains(mod.file())) continue;
            if (Jars.has(mod.file(), "fabric.mod.json")) out.add(mod.file());
        }
        return out;
    }

    /**
     * Client and server in one jar, in Mojang's obfuscated names when they are; what only one side has is annotated
     * with Fabric's {@code @Environment}.
     */
    private Path merged() {
        return Store.step("minecraft/" + minecraft.version + "/merged-" + Store.key() + ".jar", target -> {
            Path client = minecraft.file("client"), server = minecraft.server();
            try (var ignored = Progress.of("merging client and server of Minecraft " + minecraft.version);
                    JarMerger merger = new JarMerger(client.toFile(), server.toFile(), target.toFile())) {
                merger.enableSyntheticParamsOffset();
                merger.merge();
            }
        });
    }

    private synchronized MemoryMappingTree tree() throws IOException {
        if (tree != null) return tree;
        MemoryMappingTree t = new MemoryMappingTree();
        String yarn = request.extras().get(YARN);
        if (yarn == null) Mappings.mojang(t, minecraft);
        if (yarn != null || !request.platform().equals("minecraft"))
            Mappings.tiny(t, maven.file("net.fabricmc:intermediary:" + minecraft.version + ":v2"));
        if (yarn != null) Mappings.tiny(t, maven.file("net.fabricmc:yarn:" + yarn + ":v2"));
        return tree = t;
    }

    private SortedMap<String, byte[]> game(
            List<Path> libraries,
            List<Path> classpath,
            List<Path> mods,
            boolean annotated
    ) throws IOException {
        Set<String> wanted = Jars.classes(List.of(merged()));
        wanted.removeAll(Jars.classes(libraries));
        SortedMap<String, byte[]> files =
                obfuscated ? remap(merged(), wanted, classpath, Mappings.NAMED) : Jars.read(merged(), wanted::contains);
        if (!annotated) files = Classes.change(files, Classes.withoutAnnotations(d -> d.startsWith(ENVIRONMENT)));
        Access access = changesOf(mods);
        return access.isEmpty() ? files : Classes.change(files, Classes.access(access));
    }

    private SortedMap<String, byte[]> remap(Path jar, Set<String> wanted, List<Path> libraries, String to)
            throws IOException {
        MappingTree t = tree();
        int id = t.getNamespaceId(to);
        Set<String> dropped = new HashSet<>();
        for (String n : Jars.classes(List.of(jar))) {
            if (wanted.contains(n)) continue;
            String mapped = t.mapClassName(n.substring(0, n.length() - 6), id);
            dropped.add(mapped + ".class");
        }
        SortedMap<String, byte[]> out = Mappings.remap(jar, libraries, t, Mappings.OFFICIAL, to);
        out.keySet().removeAll(dropped);
        return out;
    }

    /**
     * Minecraft in intermediary names, which mods are remapped against, without what its methods do.
     */
    private Path intermediary(List<Path> libraries, List<Path> outlines) {
        return Store.step("minecraft/" + minecraft.version + "/intermediary-" + Store.key() + ".jar", target -> {
            Path merged = merged();
            tree();
            Parallel.inMemory("remapping Minecraft " + minecraft.version + " for its mods", () -> {
                Set<String> wanted = Jars.classes(List.of(merged));
                wanted.removeAll(Jars.classes(libraries));
                Path outline = target.resolveSibling("outline.jar");
                Jars.writeStep(outline, Classes.change(Jars.read(merged, Jars::isClass), Classes.withoutCode()));
                Jars.writeStep(target, remap(outline, wanted, outlines, Mappings.INTERMEDIARY));
            });
        });
    }

    private List<Path> remapMods(List<Path> mods, List<Path> libraries, List<Path> outlines, String folder)
            throws IOException {
        if (mods.isEmpty()) return List.of();
        List<Path> targets = mods.stream()
                .map(m -> Store.root().resolve(folder).resolve("mods").resolve(m.getFileName().toString()))
                .toList();
        if (targets.stream().allMatch(Files::isRegularFile)) return targets;
        List<Path> classpath = new ArrayList<>(outlines);
        classpath.add(intermediary(libraries, outlines));
        tree();
        Parallel.inMemory(
                "remapping mods for Minecraft " + minecraft.version,
                () -> writeRemapped(mods, classpath, folder)
        );
        return targets;
    }

    private void writeRemapped(List<Path> mods, List<Path> classpath, String folder) throws IOException {
        TinyRemapper remapper =
                Mappings.remapper(Mappings.provider(tree(), Mappings.INTERMEDIARY, Mappings.NAMED)).build();
        try {
            Map<Path, InputTag> tags = new LinkedHashMap<>();
            for (Path mod : mods) {
                InputTag tag = remapper.createInputTag();
                tags.put(mod, tag);
                remapper.readInputs(tag, mod);
            }
            Mappings.readClassPath(remapper, classpath);
            for (Path mod : mods) {
                Map<String, byte[]> classes = new ConcurrentSkipListMap<>();
                remapper.apply((name, bytes) -> classes.put(name + ".class", bytes), tags.get(mod));
                Store.once(folder + "/mods/" + mod.getFileName(), target -> {
                    SortedMap<String, byte[]> files =
                            Jars.read(mod,
                                    n -> !Jars.isClass(n) && !Jars.isJarMetadata(n) && !n.startsWith("META-INF/jars/"));
                    files.putAll(classes);
                    Jars.write(target, files);
                });
            }
        } finally {
            remapper.finish();
        }
    }

    /**
     * What mods change about Minecraft for those that depend on them, in the names Minecraft gets here.
     */
    private Access changesOf(List<Path> mods) throws IOException {
        Access access = new Access();
        if (mods.isEmpty()) return access;
        Names names = obfuscated ? Names.of(tree(), Mappings.INTERMEDIARY, Mappings.NAMED, true) : new Names();
        for (Path mod : mods) {
            Map<String, Object> json =
                    Json.parse(new String(Jars.read(mod, "fabric.mod.json"), StandardCharsets.UTF_8));
            String widener = Json.string(json, "accessWidener");
            byte[] text = widener == null ? null : Jars.read(mod, widener);
            if (text != null) access.widener(new String(text, StandardCharsets.UTF_8), names::in);
            Map<String, Object> injected = Json.object(Json.object(json, "custom"), "loom:injected_interfaces");
            for (String owner : injected.keySet())
                for (String added : Json.strings(injected, owner))
                    access.addInterface(names.in(owner), names.in(added));
        }
        return access;
    }

    /**
     * Fabric runs an obfuscated Minecraft with intermediary names.
     */
    Production production() throws IOException {
        if (!obfuscated) return Production.SAME;
        return new Production(
                Mappings.provider(tree(), Mappings.NAMED, Mappings.INTERMEDIARY),
                Map.of("Fabric-Mapping-Namespace", Mappings.INTERMEDIARY),
                false
        );
    }
}
