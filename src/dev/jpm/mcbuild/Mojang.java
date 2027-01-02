package dev.jpm.mcbuild;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * What Mojang publishes for one Minecraft version.
 */
final class Mojang {
    private static final String MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";

    private static List<?> published;

    final String version;
    private final Path json;
    private final Map<String, Object> meta;

    private Mojang(String version, Path json) throws IOException {
        this.version = version;
        this.json = json;
        this.meta = Json.parse(Files.readString(json));
    }

    /**
     * The files of a Minecraft version, by its name in the launcher.
     */
    static Mojang version(String version) {
        Path json = Store.step("minecraft/" + version + "/version.json", target -> {
            for (Object v : published()) {
                if (!version.equals(Json.string(v, "id"))) continue;
                Net.download(Json.string(v, "url"), Json.string(v, "sha1"), target);
                return;
            }
            throw new McBuildException("Mojang has no Minecraft version " + version);
        });
        try {
            return new Mojang(version, json);
        } catch (IOException e) {
            throw new McBuildException("Could not read " + json, e);
        }
    }

    /**
     * Mojang's list of versions, asked for once however many are made.
     */
    private static synchronized List<?> published() {
        if (published == null) published = Json.list(Json.parse(Net.text(MANIFEST)), "versions");
        return published;
    }

    /**
     * The version's own JSON, with its libraries and downloads.
     */
    Path json() {
        return json;
    }

    /**
     * Whether Mojang publishes a file: {@code client}, {@code server}, {@code client_mappings} or
     * {@code server_mappings}.
     */
    boolean has(String download) {
        return Json.object(meta, "downloads").containsKey(download);
    }

    /**
     * One of the files of {@link #has}.
     */
    Path file(String download) {
        Map<String, Object> d = Json.object(Json.object(meta, "downloads"), download);
        if (d.isEmpty()) throw new McBuildException("Mojang publishes no " + download + " for " + version);
        String extension = download.endsWith("_mappings") ? ".txt" : ".jar";
        return Store.step(
                "minecraft/" + version + "/" + download + extension,
                target -> {
                    try (var ignored = Progress.of("downloading Minecraft " + version + "'s " + download)) {
                        Net.download(Json.string(d, "url"), Json.string(d, "sha1"), target);
                    }
                }
        );
    }

    /**
     * The server's own classes: since 1.18 its jar only holds them in another jar, with its libraries.
     */
    Path server() {
        Path bundle = file("server");
        return Store.step("minecraft/" + version + "/server-unpacked.jar", target -> {
            byte[] versions = Jars.read(bundle, "META-INF/versions.list");
            if (versions == null) {
                Files.copy(bundle, target);
                return;
            }
            String path = new String(versions, StandardCharsets.UTF_8).lines().findFirst().orElseThrow().split("\t")[2];
            Files.write(target, Jars.read(bundle, "META-INF/versions/" + path));
        });
    }

    /**
     * The coordinates of the client's libraries, which include the server's but for a few it brings itself. They are the
     * ones for Linux on every machine, so that a project.lock is the same everywhere; natives are left out.
     */
    List<String> libraries() {
        List<String> out = new ArrayList<>();
        for (Object l : Json.list(meta, "libraries")) {
            String name = Json.string(l, "name");
            boolean natives =
                    name.contains(":natives-") || Json.object(Json.object(l, "downloads"), "artifact").isEmpty();
            if (!natives && allowed(Json.list(l, "rules"))) out.add(name);
        }
        return out;
    }

    static boolean allowed(List<?> rules) {
        if (rules.isEmpty()) return true;
        boolean allowed = false;
        for (Object r : rules) {
            String os = Json.string(Json.object(r, "os"), "name");
            if (os == null || os.equals("linux")) allowed = "allow".equals(Json.string(r, "action"));
        }
        return allowed;
    }

    /**
     * Whether the game's own names are obfuscated, as they were before 26.1.
     */
    boolean obfuscated() throws IOException {
        return !Jars.has(file("client"), "net/minecraft/client/Minecraft.class");
    }

    /**
     * A jar with the game's data and assets, for tests that start parts of the game.
     */
    Path resources() {
        return Store.once("resources/minecraft-" + version + "-resources.jar", target -> {
            Path server = server(), client = file("client");
            try (var ignored = Progress.of("packing the resources of Minecraft " + version)) {
                SortedMap<String, byte[]> files = new TreeMap<>(resources(server));
                files.putAll(resources(client));
                Jars.write(target, files);
            }
        });
    }

    private static SortedMap<String, byte[]> resources(Path jar) throws IOException {
        return Jars.read(
                jar,
                n -> n.startsWith("assets/") || n.startsWith("data/") || !n.contains("/") && !Jars.isClass(n)
        );
    }
}
