package dev.jpm.mcbuild;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The modules of a project and what they ask mc-build for, read from its manifests and {@code project.lock}: jpm would
 * make every dependency, or hash all of its jars, before it answers.
 */
final class Modules {
    private static final String MANIFEST = "project.jsonc";

    private Modules() {
    }

    /**
     * One {@code ext:mc-build/...} dependency of a module.
     *
     * @param module the module's name
     * @param jar    where a build puts the module's jar
     * @param name   the platform and the Minecraft version, such as {@code fabric-1.21.11}
     * @param spec   the version the module asks for
     * @param locked the exact version in {@code project.lock}, or null
     */
    record Use(String module, Path jar, String name, String spec, String locked) {
        /**
         * The version to make: the locked one when there is one.
         */
        String version() {
            return locked == null ? spec : locked;
        }

        /**
         * Where a build puts the module's bundle.
         */
        Path bundle() {
            return jar.resolveSibling(jar.getFileName().toString().replaceFirst("\\.jar$", "-bundle.jar"));
        }
    }

    /**
     * All of them, by module in the order of the workspace.
     */
    static List<Use> uses(Path project) throws IOException {
        Map<String, Object> root = Json.parse(Files.readString(project.resolve(MANIFEST)));
        Path file = project.resolve("project.lock");
        Map<String, Object> lock = Files.isRegularFile(file) ? Json.parse(Files.readString(file)) : Map.of();
        List<Use> out = new ArrayList<>();
        collect(project, root, root, lock, out);
        for (String folder : Json.strings(root, "workspace")) {
            Path dir = project.resolve(folder);
            collect(dir, Json.parse(Files.readString(dir.resolve(MANIFEST))), root, lock, out);
        }
        return out;
    }

    private static void collect(
            Path dir,
            Map<String, Object> manifest,
            Map<String, Object> root,
            Map<String, Object> lock,
            List<Use> out
    ) {
        String module = Json.string(manifest, "name");
        boolean isolated = manifest != root && Boolean.TRUE.equals(manifest.get("isolated"));
        Map<String, Object> graph = isolated ? Json.object(Json.object(lock, "isolated"), module) : lock;
        Map<String, Object> packages = Json.object(graph, "packages");
        Path jar = dir.resolve("dist").resolve(jarName(manifest, root));
        for (String scope : List.of("runtime", "dev", "test")) {
            for (Map.Entry<String, Object> d : Json.object(manifest, scope).entrySet()) {
                if (!d.getKey().startsWith(Main.PREFIX)) continue;
                String spec = d.getValue() instanceof String s ? s : Json.string(d.getValue(), "version");
                String name = d.getKey().substring(Main.PREFIX.length());
                String locked = Json.string(packages.get(d.getKey()), "version");
                out.add(new Use(module, jar, name, spec == null ? "" : spec, locked));
            }
        }
    }

    private static String jarName(Map<String, Object> manifest, Map<String, Object> root) {
        String own = Json.string(manifest, "artifactName"), version = System.getenv("JPM_VERSION_OVERRIDE");
        if (version == null || version.isBlank()) version = Json.string(manifest, "version");
        if (version == null) version = Json.string(root, "version");
        return (own == null ? Json.string(manifest, "name") : own) + "-"
                + (version == null ? "0.0.0" : version.strip()) + ".jar";
    }
}
