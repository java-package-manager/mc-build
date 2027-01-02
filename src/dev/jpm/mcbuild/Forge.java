package dev.jpm.mcbuild;

import net.fabricmc.mappingio.tree.MemoryMappingTree;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Forge and NeoForge. Both publish a userdev jar that names the MCPConfig or NeoForm to start from and holds binary
 * patches for it, so nothing is decompiled: the patched classes, the untouched ones and the loader's own become one
 * jar, access transformers are applied, and members with SRG names get Mojang's.
 */
final class Forge {
    private static final String USERDEV = "userdev";

    /**
     * What starts old versions out of ForgeGradle, named without an exact version, and nothing a mod compiles against.
     */
    private static final String LAUNCHER = "net.minecraftforge:legacydev:";

    private final Request request;
    private final String ga;
    private final String version;
    private final Maven maven;
    private final Map<String, Object> config;
    private final Path userdev;
    private final McpConfig mcp;

    private Forge(Request request, String ga, String version) throws IOException {
        this.request = request;
        this.ga = ga;
        this.version = version;
        boolean neo = ga.startsWith("net.neoforged");
        List<String> repositories = new ArrayList<>(
                neo
                        ? List.of(Maven.NEOFORGE, Maven.MOJANG, Maven.CENTRAL)
                        : List.of(Maven.FORGE, Maven.MOJANG, Maven.CENTRAL)
        );
        if (neo && ga.endsWith(":forge")) repositories.add(Maven.FORGE);
        repositories.addAll(request.repositories());
        this.maven = new Maven(repositories);
        Path jar = maven.classified(coordinates(), USERDEV);
        this.userdev = jar != null ? jar : maven.classified(coordinates(), "userdev3");
        if (userdev == null) {
            throw new McBuildException(coordinates()
                    + " cannot be used: it does not exist, or is older than the userdev"
                    + " jars mc-build reads (1.12.2-14.23.5.2851 and later)");
        }
        this.config = Json.parse(new String(Jars.read(userdev, "config.json"), StandardCharsets.UTF_8));
        this.mcp = new McpConfig(Json.string(config, "mcp"), maven);
    }

    private String coordinates() {
        return ga + ":" + version;
    }

    /**
     * Forge or NeoForge, by the platform of the request.
     */
    static Forge of(Request r) throws IOException {
        return r.platform().equals("forge") ? forge(r) : neoForge(r);
    }

    /**
     * Forge, with its version without the Minecraft version, such as {@code 52.1.20}.
     */
    private static Forge forge(Request r) throws IOException {
        r.allowExtras("mcp_snapshot", "mcp_stable");
        String ga = "net.minecraftforge:forge", prefix = r.minecraft() + "-";
        String version = r.latest() ? newest(Maven.FORGE, ga, prefix) : r.version();
        String bare = version.startsWith(prefix) ? version.substring(prefix.length()) : version;
        return new Forge(r.with(bare, r.extras()), ga, prefix + bare);
    }

    /**
     * NeoForge, whose versions start with Minecraft's, without its leading {@code 1.} before 26.1.
     */
    private static Forge neoForge(Request r) throws IOException {
        r.allowExtras();
        if (r.minecraft().equals("1.20.1")) {
            String prefix = "1.20.1-", ga = "net.neoforged:forge";
            String version = r.latest() ? newest(Maven.NEOFORGE, ga, prefix) : r.version();
            String bare = version.startsWith(prefix) ? version.substring(prefix.length()) : version;
            return new Forge(r.with(bare, r.extras()), ga, prefix + bare);
        }
        String prefix = neoForgePrefix(r.minecraft());
        String version = r.latest() ? newest(Maven.NEOFORGE, "net.neoforged:neoforge", prefix) : r.version();
        if (!version.startsWith(prefix)) {
            throw new McBuildException("NeoForge " + version + " is not for Minecraft " + r.minecraft()
                    + ", whose versions start with " + prefix);
        }
        return new Forge(r.with(version, r.extras()), "net.neoforged:neoforge", version);
    }

    static String neoForgePrefix(String minecraft) {
        String[] p = minecraft.split("\\.");
        if (p[0].equals("1")) return p[1] + "." + (p.length > 2 ? p[2] : "0") + ".";
        return p[0] + "." + p[1] + "." + (p.length > 2 ? p[2] : "0") + ".";
    }

    /**
     * The newest version with a prefix, a beta only when there is nothing else.
     */
    private static String newest(String repository, String ga, String prefix) {
        List<String> all = Maven.versions(repository, ga).stream().filter(v -> v.startsWith(prefix)).toList();
        return newest(all, prefix).orElseThrow(() -> new McBuildException("There is no " + ga + " for " + prefix));
    }

    static Optional<String> newest(List<String> versions, String prefix) {
        List<String> stable = versions.stream().filter(v -> !v.contains("-beta") && !v.contains("-alpha")).toList();
        return (stable.isEmpty() ? versions : stable).stream()
                .max((a, b) -> compare(a.substring(prefix.length()), b.substring(prefix.length())));
    }

    /**
     * Compares versions number by number.
     */
    static int compare(String a, String b) {
        String[] x = a.split("[^0-9]+"), y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length && !x[i].isEmpty() ? Long.parseLong(x[i]) : 0;
            long q = i < y.length && !y[i].isEmpty() ? Long.parseLong(y[i]) : 0;
            if (p != q) return Long.compare(p, q);
        }
        return 0;
    }

    Result make() throws IOException {
        String name = request.platform() + "-" + request.minecraft();
        String key = Store.key(coordinates(), request.extras());
        String file = name + "-" + version.replace(request.minecraft() + "-", "") + ".jar";
        requireNames();
        try (Parallel parallel = new Parallel()) {
            var resources = parallel.start(mcp.minecraft::resources);
            var libraries = parallel.start(
                    () -> maven.resolve(libraries(), Map.of()).stream().map(Maven.Resolved::file).toList()
            );
            var names = parallel.start(this::names);
            var game = parallel.start(() -> Store.once(name + "/" + key + "/" + file, target -> {
                parallel.start(() -> maven.file(universal()));
                parallel.start(() -> maven.file(patcher()));
                write(target, names, libraries);
            }));
            var mods = parallel.start(() -> mods(names.get(), key, name));
            parallel.start(() -> Production.of(request, this::production));
            List<Path> jars = new ArrayList<>(List.of(game.get()));
            jars.addAll(mods.get());
            jars.addAll(libraries.get());
            jars.add(resources.get());
            return new Result(request.spec(), jars);
        }
    }

    private String universal() {
        return Json.string(config, "universal");
    }

    private String patcher() {
        return Json.string(Json.object(config, "binpatcher"), "version");
    }

    private List<Maven.Dep> libraries() {
        List<Maven.Dep> deps = new ArrayList<>();
        for (String list : List.of("libraries", "modules"))
            for (String l : Json.strings(config, list))
                if (!l.endsWith("@zip") && !l.startsWith(LAUNCHER)) deps.add(new Maven.Dep(l, true));
        for (String l : Json.strings(Json.object(config, "extraDependencies"), "compileOnly"))
            deps.add(new Maven.Dep(l, true));
        for (String l : mcp.libraries()) deps.add(new Maven.Dep(l, false));
        for (String l : mcp.minecraft.libraries()) deps.add(new Maven.Dep(l, false));
        return deps;
    }

    private void write(Path target, Parallel.Task<Names> names, Parallel.Task<List<Path>> libraries)
            throws IOException {
        boolean obfuscated = Boolean.TRUE.equals(config.get("notchObf"));
        Path clean = obfuscated ? mcp.obfuscated() : mcp.jar();
        Path dir = target.getParent(), patched = patched(clean, dir), universal = maven.file(universal());
        List<Path> classpath = obfuscated ? libraries.get() : List.of();
        Names known = names.get();
        mcp.mappings();
        Parallel.inMemory("remapping " + coordinates(), () -> {
            SortedMap<String, byte[]> files = files(clean, patched, universal);
            if (obfuscated) files = deobfuscated(files, classpath, dir);
            files = Classes.change(files, Classes.access(accessTransformers()));
            Jars.write(target, known.isEmpty() ? files : Classes.change(files, Classes.rename(known)));
        });
    }

    private SortedMap<String, byte[]> files(Path clean, Path patched, Path universal) throws IOException {
        SortedMap<String, byte[]> files = Jars.read(clean, Jars::isClass);
        files.putAll(Jars.read(patched, Jars::isClass));
        files.putAll(Jars.read(universal, n -> !Jars.isJarMetadata(n)));
        byte[] manifest = Jars.read(universal, "META-INF/MANIFEST.MF");
        if (manifest != null) files.put("META-INF/MANIFEST.MF", unsigned(manifest));
        files.putAll(inject());
        return files;
    }

    private SortedMap<String, byte[]> deobfuscated(SortedMap<String, byte[]> files, List<Path> classpath, Path dir)
            throws IOException {
        MemoryMappingTree tree = new MemoryMappingTree();
        Mappings.srg(tree, mcp.mappings());
        Mappings.describeFields(tree, files);
        Path jar = dir.resolve("obfuscated.jar");
        Jars.writeStep(jar, files);
        SortedMap<String, byte[]> out = new TreeMap<>(files);
        out.keySet().removeIf(Jars::isClass);
        out.putAll(Mappings.remap(jar, classpath, tree, Mappings.OFFICIAL, Mappings.SRG));
        return out;
    }

    /**
     * The main section of a manifest, as the others hold the checksums of a signature.
     */
    private static byte[] unsigned(byte[] manifest) {
        String text = new String(manifest, StandardCharsets.UTF_8).replace("\r\n", "\n");
        int end = text.indexOf("\n\n");
        return (end < 0 ? text : text.substring(0, end + 2)).getBytes(StandardCharsets.UTF_8);
    }

    private SortedMap<String, byte[]> inject() throws IOException {
        String prefix = Json.string(config, "inject");
        SortedMap<String, byte[]> out = new TreeMap<>();
        if (prefix == null) return out;
        Jars.read(userdev, n -> n.startsWith(prefix)).forEach((n, b) -> out.put(n.substring(prefix.length()), b));
        return out;
    }

    private Path patched(Path clean, Path dir) throws IOException {
        Path patches = dir.resolve("patches.lzma"), output = dir.resolve("patched.jar");
        Files.write(patches, Jars.read(userdev, Json.string(config, "binpatches")));
        List<String> args = Json.strings(Json.object(config, "binpatcher"), "args").stream()
                .map(a -> a.replace("{clean}", clean.toString())
                        .replace("{output}", output.toString())
                        .replace("{patch}", patches.toString()))
                .toList();
        Path tool = maven.file(patcher());
        Tool.run(coordinates() + ": patching", List.of(tool), null, List.of(), args, dir);
        return output;
    }

    private Access accessTransformers() throws IOException {
        List<String> paths = config.get("ats") instanceof String folder ? List.of(folder) : Json.strings(config, "ats");
        Access access = new Access();
        for (byte[] file : Jars.read(userdev, n -> paths.stream().anyMatch(n::startsWith)).values())
            access.transformer(new String(file, StandardCharsets.UTF_8));
        return access;
    }

    /**
     * The names for SRG ids: Mojang's, or MCP's when asked for or before 1.14.4, which has none of Mojang's.
     */
    private Names names() throws IOException {
        for (String channel : List.of("mcp_snapshot", "mcp_stable")) {
            String v = request.extras().get(channel);
            if (v == null) continue;
            Path zip = maven.file("de.oceanlabs.mcp:" + channel + ":" + v + "@zip");
            Names names = new Names();
            for (String csv : List.of("fields.csv", "methods.csv"))
                names.csv(new String(Jars.read(zip, csv), StandardCharsets.UTF_8));
            return names;
        }
        if (!hasIds()) return new Names();
        MemoryMappingTree tree = new MemoryMappingTree();
        Mappings.mojang(tree, mcp.minecraft);
        Mappings.srg(tree, mcp.mappings());
        return Names.of(tree, Mappings.SRG, Mappings.NAMED, false);
    }

    private boolean hasIds() throws IOException {
        return !ga.equals("net.neoforged:neoforge") && mcp.mappings() != null && mcp.minecraft.obfuscated();
    }

    /**
     * Fails when {@link #names} has to come from Mojang, which has none, before anything is made.
     */
    private void requireNames() throws IOException {
        boolean named = request.extras().containsKey("mcp_snapshot") || request.extras().containsKey("mcp_stable");
        if (named || mcp.minecraft.has("client_mappings") || !hasIds()) return;
        throw new McBuildException("Mojang publishes no names for Minecraft " + mcp.minecraft.version
                + ": name MCP's, such as \"" + request.version() + " mcp_snapshot@20180921-1.13\"");
    }

    /**
     * Mods named in the version, with Mojang's names instead of SRG ids.
     */
    private List<Path> mods(Names names, String key, String name) {
        List<Maven.Dep> deps = new ArrayList<>();
        request.packages().forEach((k, v) -> deps.add(new Maven.Dep(k + ":" + v, false)));
        List<Path> out = new ArrayList<>();
        if (deps.isEmpty()) return out;
        for (Maven.Resolved mod : maven.resolve(deps, new LinkedHashMap<>())) {
            if (names.isEmpty()) out.add(mod.file());
            else out.add(Store.once(
                    name + "/" + key + "/mods/" + mod.file().getFileName(),
                    target -> Jars.write(target, Classes.change(
                            Jars.read(mod.file(), n -> !Jars.isJarMetadata(n)),
                            Classes.rename(names)
                    ))
            ));
        }
        return out;
    }

    /**
     * Forge ran Minecraft with SRG names for members until 1.20.6, as NeoForge did for 1.20.1, and only finds Mixin
     * configurations through the manifest.
     */
    Production production() throws IOException {
        if (ga.equals("net.neoforged:neoforge")) return Production.SAME;
        if (compare(request.minecraft(), "1.20.6") >= 0) return new Production(null, Map.of(), true);
        MemoryMappingTree tree = new MemoryMappingTree();
        boolean mojang = mcp.minecraft.has("client_mappings");
        if (mojang) Mappings.mojang(tree, mcp.minecraft);
        Mappings.srg(tree, mcp.mappings());
        if (!mojang) Mappings.describeFields(tree, Jars.read(mcp.obfuscated(), Jars::isClass));
        return new Production(Mappings.toSrg(tree, names()), Map.of("Mapping-Namespace", Mappings.SRG), true);
    }
}
