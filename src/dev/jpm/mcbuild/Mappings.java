package dev.jpm.mcbuild;

import net.fabricmc.mappingio.MappingReader;
import net.fabricmc.mappingio.adapter.MappingNsRenamer;
import net.fabricmc.mappingio.adapter.MappingSourceNsSwitch;
import net.fabricmc.mappingio.format.MappingFormat;
import net.fabricmc.mappingio.format.proguard.ProGuardFileReader;
import net.fabricmc.mappingio.tree.MappingTree;
import net.fabricmc.mappingio.tree.MemoryMappingTree;
import net.fabricmc.tinyremapper.IMappingProvider;
import net.fabricmc.tinyremapper.TinyRemapper;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.stream.Stream;

/**
 * Mapping files as one tree, from Mojang's obfuscated names ({@link #OFFICIAL}) to those of the other namespaces.
 */
final class Mappings {
    static final String OFFICIAL = "official";
    static final String INTERMEDIARY = "intermediary";
    static final String SRG = "srg";
    static final String NAMED = "named";

    private Mappings() {
    }

    /**
     * Adds Mojang's own names as {@link #NAMED}.
     */
    static void mojang(MemoryMappingTree tree, Mojang minecraft) throws IOException {
        for (String side : List.of("client_mappings", "server_mappings")) {
            if (!minecraft.has(side)) continue;
            try (var in = Files.newBufferedReader(minecraft.file(side))) {
                ProGuardFileReader.read(in, NAMED, OFFICIAL, new MappingSourceNsSwitch(tree, OFFICIAL));
            }
        }
    }

    /**
     * Adds a jar of Fabric's, {@code net.fabricmc:intermediary} or {@code net.fabricmc:yarn}, with its own namespaces.
     * Those of Yarn for 1.14 to 1.14.2 have their columns the other way round than their first line says.
     */
    static void tiny(MemoryMappingTree tree, Path jar) throws IOException {
        byte[] file = Jars.read(jar, "mappings/mappings.tiny");
        if (file == null) throw new McBuildException(jar.getFileName() + " has no mappings");
        String text = new String(file, StandardCharsets.UTF_8);
        String header = "tiny\t2\t0\t" + INTERMEDIARY + "\t" + NAMED;
        if (text.startsWith(header) && !text.contains("\nc\tnet/minecraft/class_")) {
            String swapped = "tiny\t2\t0\t" + NAMED + "\t" + INTERMEDIARY + text.substring(header.length());
            MappingReader.read(new StringReader(swapped), new MappingSourceNsSwitch(tree, INTERMEDIARY));
        } else {
            MappingReader.read(new StringReader(text), tree);
        }
    }

    /**
     * Adds MCPConfig's names as {@link #SRG}.
     */
    static void srg(MemoryMappingTree tree, Path file) throws IOException {
        String start;
        try (var in = Files.newBufferedReader(file)) {
            start = in.readLine();
        }
        MappingFormat format = start.startsWith("tsrg2") ? MappingFormat.TSRG_2_FILE : MappingFormat.TSRG_FILE;
        List<String> namespaces = MappingReader.getNamespaces(file, format);
        Map<String, String> renamed = Map.of(namespaces.getFirst(), OFFICIAL, namespaces.get(1), SRG);
        MappingReader.read(file, format, new MappingNsRenamer(tree, renamed));
    }

    /**
     * Gives fields the types they have in class files, which MCPConfig's names leave out: without them, a field can not
     * be told from an inherited one of the same name.
     */
    static void describeFields(MemoryMappingTree tree, Map<String, byte[]> files) {
        for (MappingTree.ClassMapping c : tree.getClasses()) {
            byte[] file = files.get(c.getSrcName() + ".class");
            if (file == null) continue;
            ClassNode node = new ClassNode();
            new ClassReader(file).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
            Map<String, String> types = new HashMap<>();
            for (FieldNode f : node.fields) types.put(f.name, f.desc);
            for (MappingTree.FieldMapping f : List.copyOf(c.getFields())) {
                String type = types.get(f.getSrcName());
                if (f.getSrcDesc() == null && type != null) f.setSrcDesc(type);
            }
        }
    }

    /**
     * The mappings from one namespace to another, as tiny-remapper takes them.
     */
    static IMappingProvider provider(MappingTree tree, String from, String to) {
        int f = tree.getNamespaceId(from), t = tree.getNamespaceId(to);
        return out -> {
            for (MappingTree.ClassMapping c : tree.getClasses()) {
                String owner = c.getName(f);
                if (owner == null) continue;
                if (c.getName(t) != null) out.acceptClass(owner, c.getName(t));
                for (MappingTree.FieldMapping m : c.getFields()) {
                    if (m.getName(f) != null && m.getName(t) != null && m.getDesc(f) != null)
                        out.acceptField(new IMappingProvider.Member(owner, m.getName(f), m.getDesc(f)), m.getName(t));
                }
                for (MappingTree.MethodMapping m : c.getMethods()) {
                    if (m.getName(f) != null && m.getName(t) != null)
                        out.acceptMethod(new IMappingProvider.Member(owner, m.getName(f), m.getDesc(f)), m.getName(t));
                }
            }
        };
    }

    /**
     * From the names that {@code names} gives to SRG ids back to those, in classes named like in {@link #SRG}.
     */
    static IMappingProvider toSrg(MappingTree tree, Names names) {
        int srg = tree.getNamespaceId(SRG);
        return out -> {
            for (MappingTree.ClassMapping c : tree.getClasses()) {
                String owner = c.getName(srg);
                if (owner == null) continue;
                for (MappingTree.FieldMapping m : c.getFields()) {
                    String id = m.getName(srg), type = m.getDesc(srg);
                    if (id != null && type != null && !names.ofMember(id).equals(id))
                        out.acceptField(new IMappingProvider.Member(owner, names.ofMember(id), type), id);
                }
                for (MappingTree.MethodMapping m : c.getMethods()) {
                    String id = m.getName(srg);
                    if (id != null && !names.ofMember(id).equals(id))
                        out.acceptMethod(new IMappingProvider.Member(owner, names.ofMember(id), m.getDesc(srg)), id);
                }
            }
        };
    }

    /**
     * A remapper set up like the platforms' own, for names from {@link #provider}.
     */
    static TinyRemapper.Builder remapper(IMappingProvider names) {
        return TinyRemapper.newRemapper()
                .withMappings(names)
                .renameInvalidLocals(true)
                .rebuildSourceFilenames(true)
                .inferNameFromSameLvIndex(true)
                .ignoreConflicts(true);
    }

    /**
     * Gives a remapper the classes that others are made with, but not those that a library has for a newer Java: it would
     * go through all of Minecraft again for each Java version that one of the libraries names.
     */
    static void readClassPath(TinyRemapper remapper, List<Path> jars) throws IOException {
        List<FileSystem> open = new ArrayList<>();
        try {
            List<Path> folders = new ArrayList<>();
            for (Path jar : jars) {
                FileSystem files = FileSystems.newFileSystem(jar);
                open.add(files);
                try (Stream<Path> top = Files.list(files.getPath("/"))) {
                    top.filter(p -> !p.getFileName().toString().startsWith("META-INF")).forEach(folders::add);
                }
            }
            remapper.readClassPath(folders.toArray(Path[]::new));
        } finally {
            for (FileSystem files : open) files.close();
        }
    }

    /**
     * Jars without what their methods do, which a remapper would read each time and only needs to rename the arguments of
     * methods, which are not renamed here. All versions that have a library share the one made of it.
     */
    static List<Path> outlines(List<Path> jars) throws IOException {
        List<Path> out = new ArrayList<>();
        try (Parallel parallel = new Parallel()) {
            List<Parallel.Task<Path>> made = jars.stream().map(j -> parallel.start(() -> outline(j))).toList();
            for (Parallel.Task<Path> outline : made) out.add(outline.get());
        }
        return out;
    }

    private static Path outline(Path jar) throws IOException {
        return Store.step("outlines/" + Store.key(Store.hash(jar, "SHA-256")) + ".jar", target -> {
            SortedMap<String, byte[]> classes =
                    Jars.read(jar,
                            n -> Jars.isClass(n) && !n.startsWith("META-INF/") && !n.endsWith("module-info.class"));
            Jars.writeStep(target, Classes.change(classes, Classes.withoutCode()));
        });
    }

    /**
     * The classes of a jar in other names, by file name.
     */
    static SortedMap<String, byte[]> remap(Path jar, List<Path> classpath, MappingTree tree, String from, String to)
            throws IOException {
        Map<String, byte[]> out = new ConcurrentSkipListMap<>();
        TinyRemapper remapper = remapper(provider(tree, from, to)).build();
        try {
            remapper.readInputs(jar);
            readClassPath(remapper, classpath);
            remapper.apply((name, bytes) -> out.put(name + ".class", bytes));
        } finally {
            remapper.finish();
        }
        return new TreeMap<>(out);
    }
}
