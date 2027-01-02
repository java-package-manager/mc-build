package dev.jpm.mcbuild;

import dev.jpm.api.log.Log;
import net.fabricmc.tinyremapper.IMappingProvider;
import net.fabricmc.tinyremapper.TinyRemapper;
import net.fabricmc.tinyremapper.extension.mixin.MixinExtension;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.jar.Attributes;
import java.util.jar.Manifest;

/**
 * Makes the bundles that a build left in {@code dist/} loadable by their platforms: with the names the platform runs
 * with, where those are not Mojang's, and the manifest attributes it looks for.
 */
final class Packaging {
    private static final List<String> DESCRIPTORS =
            List.of("fabric.mod.json", "META-INF/mods.toml", "mcmod.info", "plugin.yml", "paper-plugin.yml");

    private Packaging() {
    }

    /**
     * Finishes the bundles of every module that depends on one of mc-build's platforms.
     */
    static void finish(Path project) throws IOException {
        Map<Path, List<Modules.Use>> byBundle = new LinkedHashMap<>();
        for (Modules.Use use : Modules.uses(project)) {
            if (use.locked() == null) continue;
            Path known = Store.result(use.name(), use.locked());
            if (Files.exists(known)) Store.used(known);
            byBundle.computeIfAbsent(use.bundle(), b -> new ArrayList<>()).add(use);
        }
        try (Parallel parallel = new Parallel()) {
            List<Parallel.Task<List<Modules.Use>>> finished =
                    byBundle.values().stream().map(uses -> parallel.start(() -> finish(uses))).toList();
            for (Parallel.Task<List<Modules.Use>> uses : finished)
                for (Modules.Use use : uses.get())
                    Log.step("Finished", project.relativize(use.bundle()) + " for " + use.name());
        }
    }

    /**
     * Finishes the bundle of one module. Returns those of its dependencies that it was changed for.
     */
    private static List<Modules.Use> finish(List<Modules.Use> uses) throws IOException {
        List<Modules.Use> out = new ArrayList<>();
        for (Modules.Use use : uses) {
            Request request = Request.parse(use.name(), use.locked());
            if (Files.isRegularFile(use.bundle())) {
                if (finish(request, use.bundle())) out.add(use);
            } else if (Files.isRegularFile(use.jar()) && isMod(use.jar()) && Production.of(request).names() != null) {
                Log.warn(use.module() + " is a mod or plugin for " + use.name()
                        + ", which runs with other names than it is compiled"
                        + " with: set \"package\": \"bundle\" for a jar that works there");
            }
        }
        return out;
    }

    private static boolean isMod(Path jar) throws IOException {
        for (String d : DESCRIPTORS) if (Jars.has(jar, d)) return true;
        return false;
    }

    /**
     * Finishes one bundle, in place. Returns whether there was something to do.
     */
    static boolean finish(Request request, Path bundle) throws IOException {
        Production production = Production.of(request);
        byte[] before = Jars.read(bundle, "META-INF/MANIFEST.MF");
        Manifest manifest = before == null ? new Manifest() : new Manifest(new ByteArrayInputStream(before));
        Attributes main = manifest.getMainAttributes();
        main.putIfAbsent(Attributes.Name.MANIFEST_VERSION, "1.0");
        Map<String, String> wanted = new TreeMap<>(production.manifest());
        if (production.mixins()) {
            String configs = String.join(
                    ",",
                    Jars.read(bundle, n -> n.indexOf('/') < 0 && n.endsWith(".mixins.json")).keySet()
            );
            if (!configs.isEmpty()) wanted.put("MixinConfigs", configs);
        }
        wanted.entrySet().removeIf(w -> w.getValue().equals(main.getValue(w.getKey())));
        if (wanted.isEmpty()) return false;
        wanted.forEach(main::putValue);
        if (production.names() == null) {
            write(bundle, manifest, new TreeMap<>());
            return true;
        }
        Result built = Main.resolve(request.platform() + "-" + request.minecraft(), request.spec());
        List<Path> classpath = Mappings.outlines(built.jars());
        Parallel.inMemory("finishing " + bundle.getFileName(),
                () -> write(bundle, manifest, remapped(bundle, production.names(), classpath)));
        return true;
    }

    private static void write(Path bundle, Manifest manifest, SortedMap<String, byte[]> changed) throws IOException {
        SortedMap<String, byte[]> files = Jars.read(bundle, n -> true);
        files.putAll(changed);
        ByteArrayOutputStream after = new ByteArrayOutputStream();
        manifest.write(after);
        files.put("META-INF/MANIFEST.MF", after.toByteArray());
        Path part = Files.createTempFile(bundle.getParent(), ".finish", ".jar");
        try {
            Jars.write(part, files);
            Files.move(part, bundle, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private static SortedMap<String, byte[]> remapped(Path bundle, IMappingProvider names, List<Path> classpath)
            throws IOException {
        Map<String, byte[]> out = new ConcurrentSkipListMap<>();
        TinyRemapper remapper = Mappings.remapper(names).extension(new MixinExtension()).build();
        try {
            remapper.readInputs(bundle);
            Mappings.readClassPath(remapper, classpath);
            remapper.apply((name, bytes) -> {
                boolean special = name.startsWith("META-INF/versions/") || name.endsWith("module-info");
                if (!special) out.put(name + ".class", bytes);
            });
        } finally {
            remapper.finish();
        }
        return new TreeMap<>(out);
    }
}
