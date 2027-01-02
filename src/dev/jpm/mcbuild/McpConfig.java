package dev.jpm.mcbuild;

import net.fabricmc.mappingio.tree.MappingTree;
import net.fabricmc.mappingio.tree.MemoryMappingTree;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Forge's MCPConfig and NeoForge's NeoForm: a zip that says, step by step, how to make Minecraft's sources. mc-build
 * runs its steps up to the one that decompiles, which gives the merged jar in the names that the loaders' binary
 * patches are made for.
 */
final class McpConfig {
    private static final String SIDE = "joined";
    private static final Set<String> SOURCE_STEPS = Set.of("mcinject", "decompile", "inject", "patch");
    private static final Pattern OUTPUT = Pattern.compile("\\{(\\w+Output)}");

    private final String coordinates;
    private final Path zip;
    private final Maven maven;
    private final Map<String, Object> config;
    final Mojang minecraft;

    McpConfig(String coordinates, Maven maven) throws IOException {
        this.coordinates = coordinates;
        this.maven = maven;
        this.zip = maven.file(coordinates);
        this.config = Json.parse(new String(Jars.read(zip, "config.json"), StandardCharsets.UTF_8));
        this.minecraft = Mojang.version(Json.string(config, "version"));
    }

    /**
     * The libraries it adds to Minecraft's own.
     */
    List<String> libraries() {
        return Json.strings(Json.object(config, "libraries"), SIDE);
    }

    /**
     * Minecraft for client and server in one jar, in the names of MCPConfig (SRG names for members) or NeoForm (Mojang's).
     */
    Path jar() {
        return jar("", SOURCE_STEPS);
    }

    /**
     * The same before it is renamed, in Mojang's obfuscated names, which the patches of Forge for 1.12.2 are made for.
     */
    Path obfuscated() {
        Set<String> steps = new HashSet<>(SOURCE_STEPS);
        steps.add("rename");
        return jar("-obfuscated", steps);
    }

    private Path jar(String suffix, Set<String> until) {
        String key = Store.key(coordinates);
        return Store.step("mcp/" + minecraft.version + "-" + key + suffix + ".jar", target -> {
            Path dir = Files.createDirectories(target.resolveSibling("steps"));
            Files.copy(run(dir, until), target);
        });
    }

    /**
     * MCPConfig's names for Mojang's obfuscated ones, or null when Minecraft was not obfuscated.
     */
    Path mappings() {
        String path = Json.string(Json.object(config, "data"), "mappings");
        if (path == null) return null;
        return Store.step(
                "mcp/" + minecraft.version + "-" + Store.key(coordinates) + ".tsrg",
                target -> Files.write(target, Jars.read(zip, path))
        );
    }

    private Path run(Path dir, Set<String> until) throws IOException {
        Map<String, String> values = new HashMap<>();
        values.put("version", minecraft.version);
        values.put("side", SIDE);
        for (Map.Entry<String, Object> data : Json.object(config, "data").entrySet()) {
            if (data.getValue() instanceof String path && !path.endsWith("/")) {
                Path file = dir.resolve("data-" + data.getKey());
                Files.write(file, Jars.read(zip, path));
                values.put(data.getKey(), file.toString());
            }
        }
        try (Parallel parallel = new Parallel()) {
            return run(dir, until, values, parallel);
        }
    }

    /**
     * Runs each step as soon as the steps whose outputs it names are done.
     */
    private Path run(Path dir, Set<String> until, Map<String, String> values, Parallel parallel) throws IOException {
        Map<String, Parallel.Task<Path>> outputs = new LinkedHashMap<>();
        String last = null;
        for (Object step : Json.list(Json.object(config, "steps"), SIDE)) {
            String type = Json.string(step, "type");
            String name = Json.string(step, "name") == null ? type : Json.string(step, "name");
            if (until.contains(type)) break;
            Map<String, Parallel.Task<Path>> needed = new HashMap<>(outputs);
            needed.keySet().retainAll(outputsNamed(type, step));
            outputs.put(name + "Output", parallel.start(() -> {
                Map<String, String> filled = new HashMap<>(values);
                for (var output : needed.entrySet()) filled.put(output.getKey(), output.getValue().get().toString());
                return step(type, name, step, filled, dir);
            }));
            boolean game = Json.string(step, "input") != null || type.equals("merge") || type.equals("preProcessJar");
            if (game) last = name + "Output";
        }
        if (last == null) throw new McBuildException(coordinates + " has no steps mc-build knows");
        for (Parallel.Task<Path> output : outputs.values()) output.get();
        return outputs.get(last).get();
    }

    private Set<String> outputsNamed(String type, Object step) {
        String text = step + " " + Json.strings(Json.object(Json.object(config, "functions"), type), "args");
        return OUTPUT.matcher(text).results().map(m -> m.group(1)).collect(Collectors.toSet());
    }

    private Path step(String type, String name, Object step, Map<String, String> outputs, Path dir) throws IOException {
        return switch (type) {
            case "downloadManifest", "downloadJson" -> minecraft.json();
            case "downloadClient" -> minecraft.file("client");
            case "downloadServer" -> minecraft.file("server");
            case "downloadClientMappings" -> minecraft.file("client_mappings");
            case "downloadServerMappings" -> minecraft.file("server_mappings");
            case "listLibraries" -> listLibraries(dir);
            case "strip" ->
                    strip(Path.of(fill(Json.string(step, "input"), Map.of(), outputs)), dir.resolve(name + ".jar"));
            default -> function(type, name, step, outputs, dir);
        };
    }

    private Path listLibraries(Path dir) throws IOException {
        List<Maven.Dep> deps = new ArrayList<>();
        for (String l : minecraft.libraries()) deps.add(new Maven.Dep(l, false));
        for (String l : libraries()) deps.add(new Maven.Dep(l, false));
        List<String> lines = maven.resolve(deps, Map.of()).stream().map(r -> "-e=" + r.file()).toList();
        return Files.write(dir.resolve("libraries.txt"), lines);
    }

    /**
     * Keeps the game's own classes: those the mappings name, as old server jars have their libraries in them too.
     */
    private Path strip(Path jar, Path target) throws IOException {
        MemoryMappingTree tree = new MemoryMappingTree();
        Path mappings = mappings();
        if (mappings != null) Mappings.srg(tree, mappings);
        Set<String> own = tree.getClasses().stream()
                .map(MappingTree.ClassMapping::getSrcName)
                .map(n -> n + ".class")
                .collect(Collectors.toSet());
        Jars.writeStep(target, Jars.read(jar, n -> Jars.isClass(n) && (own.isEmpty() || own.contains(n))));
        return target;
    }

    private Path function(String type, String name, Object step, Map<String, String> outputs, Path dir)
            throws IOException {
        Map<String, Object> f = Json.object(Json.object(config, "functions"), type);
        if (f.isEmpty()) throw new McBuildException(coordinates + " has a step mc-build does not know: " + type);
        List<Path> classpath = new ArrayList<>();
        if (Json.string(f, "version") != null) classpath.add(maven.file(Json.string(f, "version")));
        for (String c : Json.strings(f, "classpath")) classpath.add(maven.file(c));
        Path output = dir.resolve(name + (type.equals("mergeMappings") ? ".tsrg" : ".jar"));
        Map<String, String> own = new HashMap<>();
        own.put("output", output.toString());
        own.put("log", dir.resolve(name + ".log").toString());
        if (step instanceof Map<?, ?> values) {
            for (Map.Entry<?, ?> v : values.entrySet())
                own.put(String.valueOf(v.getKey()), fill(String.valueOf(v.getValue()), Map.of(), outputs));
        }
        List<String> args = Json.strings(f, "args").stream().map(a -> fill(a, own, outputs)).toList();
        Tool.run(
                coordinates + ": " + name,
                classpath,
                Json.string(f, "main_class"),
                Json.strings(f, "jvmargs"),
                args,
                dir
        );
        if (!Files.isRegularFile(output)) throw new McBuildException(coordinates + ": " + name + " made no output");
        return output;
    }

    private static String fill(String text, Map<String, String> own, Map<String, String> outputs) {
        String out = text;
        for (Map<String, String> values : List.of(own, outputs))
            for (Map.Entry<String, String> v : values.entrySet())
                out = out.replace("{" + v.getKey() + "}", v.getValue());
        return out;
    }
}
