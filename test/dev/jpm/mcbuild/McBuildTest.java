package dev.jpm.mcbuild;

import dev.jpm.api.json.Jsonc;
import net.fabricmc.mappingio.tree.MemoryMappingTree;
import net.fabricmc.tinyremapper.IMappingProvider;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McBuildTest {
    @Nested
    class Requests {
        @Test
        void readsPlatformVersionAndExtras() {
            Request r =
                    Request.parse("fabric-1.20.1", "0.20.1 fabric-api@0.92.9+1.20.1 a.b:c@1 https://maven.example.org");
            assertEquals("fabric", r.platform());
            assertEquals("1.20.1", r.minecraft());
            assertEquals("0.20.1", r.version());
            assertEquals(Map.of("fabric-api", "0.92.9+1.20.1", "a.b:c", "1"), r.extras());
            assertEquals(Map.of("a.b:c", "1"), r.packages());
            assertEquals(List.of("https://maven.example.org/"), r.repositories());
            assertTrue(r.exact());
        }

        @Test
        void whatItWritesAsksForTheSameAgain() {
            String spec = "0.20.1 fabric-api@0.92.9+1.20.1 https://maven.example.org/";
            assertEquals(spec, Request.parse("fabric-1.20.1", spec).spec());
        }

        @Test
        void noVersionIsTheLatest() {
            for (String spec : List.of("", "*", "latest", " yarn@1 ")) {
                Request r = Request.parse("fabric-1.20.1", spec);
                assertTrue(r.latest(), spec);
                assertFalse(r.exact(), spec);
            }
            assertFalse(Request.parse("fabric-1.20.1", "0.20.1 fabric-api@latest").exact());
        }

        @Test
        void versionsWithADashStayWhole() {
            assertEquals("26.3-snapshot-1", Request.parse("fabric-26.3-snapshot-1", "").minecraft());
        }

        @Test
        void saysWhatIsWrong() {
            assertThrows(McBuildException.class, () -> Request.parse("fabric", ""));
            assertThrows(McBuildException.class, () -> Request.parse("fabric-1.20.1", "0.20.1 0.92.9"));
            Request r = Request.parse("fabric-1.20.1", "0.20.1 fabricapi@1");
            assertTrue(assertThrows(McBuildException.class, () -> r.allowExtras("fabric-api")).getMessage()
                    .contains("fabric-api@"));
        }
    }

    @Nested
    class Versions {
        @Test
        void neoForgeVersionsStartWithMinecrafts() {
            assertEquals("21.1.", Forge.neoForgePrefix("1.21.1"));
            assertEquals("21.0.", Forge.neoForgePrefix("1.21"));
            assertEquals("26.1.0.", Forge.neoForgePrefix("26.1"));
            assertEquals("26.1.2.", Forge.neoForgePrefix("26.1.2"));
        }

        @Test
        void theNewestIsComparedByNumberAndABetaOnlyWithoutOthers() {
            assertEquals("21.1.10", Forge.newest(List.of("21.1.9", "21.1.10", "21.1.11-beta"), "21.1.").orElseThrow());
            assertEquals("21.2.1-beta", Forge.newest(List.of("21.2.0-beta", "21.2.1-beta"), "21.2.").orElseThrow());
            assertTrue(Forge.newest(List.of(), "1.").isEmpty());
        }

        @Test
        void librariesAreThoseForLinuxOnEveryMachine() {
            Object osx = Map.of("action", "allow", "os", Map.of("name", "osx"));
            Object linux = Map.of("action", "allow", "os", Map.of("name", "linux"));
            Object notOsx = Map.of("action", "disallow", "os", Map.of("name", "osx"));
            Object all = Map.of("action", "allow");
            assertTrue(Mojang.allowed(List.of()));
            assertFalse(Mojang.allowed(List.of(osx)));
            assertTrue(Mojang.allowed(List.of(linux)));
            assertTrue(Mojang.allowed(List.of(all, notOsx)));
        }
    }

    @Nested
    class AccessRules {
        @Test
        void transformersRaiseAccessAndNeverLowerIt() {
            Access access = new Access();
            access.transformer("""
                    # a comment
                    public a.B
                    protected-f a.B field # why
                    public a.B method(I)V
                    default a.B *()
                    """);
            assertEquals(Opcodes.ACC_PUBLIC, access.ofClass("a/B", 0));
            assertEquals(Opcodes.ACC_PROTECTED,
                    access.ofField("a/B", "field", Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL));
            assertEquals(Opcodes.ACC_PUBLIC, access.ofField("a/B", "field", Opcodes.ACC_PUBLIC));
            assertEquals(Opcodes.ACC_PUBLIC, access.ofMethod("a/B", "method", "(I)V", Opcodes.ACC_PRIVATE));
            assertEquals(0, access.ofMethod("a/B", "other", "()V", Opcodes.ACC_PRIVATE));
            assertEquals(Opcodes.ACC_PRIVATE, access.ofMethod("a/C", "other", "()V", Opcodes.ACC_PRIVATE));
        }

        @Test
        void onlyTheTransitiveRulesOfAWidenerApply() {
            Access access = new Access();
            access.widener("""
                    accessWidener v2 intermediary
                    accessible class a/Own
                    transitive-accessible class a/Shared
                    transitive-mutable field a/Shared value I
                    transitive-inject-interface a/Shared b/Added
                    """, name -> name.replace("a/Shared", "named/Shared"));
            assertFalse(access.changes("a/Own"));
            assertEquals(Opcodes.ACC_PUBLIC, access.ofClass("named/Shared", 0));
            assertEquals(
                    Opcodes.ACC_PRIVATE,
                    access.ofField("named/Shared", "value", Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)
            );
            assertEquals(List.of("b/Added"), List.copyOf(access.interfacesOf("named/Shared")));
        }

        @Test
        void addedInterfacesAreInTheSignatureOfAGenericClass() {
            Access access = new Access();
            access.addInterface("a/B", "b/Added<TT;>");
            ClassWriter writer = new ClassWriter(0);
            writer.visit(Opcodes.V17, 0, "a/B", "<T:Ljava/lang/Object;>Ljava/lang/Object;", "java/lang/Object", null);
            ClassNode node = new ClassNode();
            new ClassReader(Classes.access(access).apply(writer.toByteArray())).accept(node, 0);
            assertEquals(List.of("b/Added"), node.interfaces);
            assertEquals("<T:Ljava/lang/Object;>Ljava/lang/Object;Lb/Added<TT;>;", node.signature);
        }
    }

    @Nested
    class Mapped {
        private static final String INTERMEDIARY = "tiny\t2\t0\tofficial\tintermediary\n"
                + "c\ta\tnet/minecraft/class_1\n\tf\tI\ta\tfield_2\n\tm\t()La;\tb\tmethod_3\n";

        @TempDir
        Path dir;

        private Path jar(String name, String mappings) throws IOException {
            Path jar = dir.resolve(name);
            Jars.write(jar, new TreeMap<>(Map.of("mappings/mappings.tiny", mappings.getBytes(StandardCharsets.UTF_8))));
            return jar;
        }

        private Names names(String yarn) throws IOException {
            MemoryMappingTree tree = new MemoryMappingTree();
            Mappings.tiny(tree, jar("intermediary.jar", INTERMEDIARY));
            Mappings.tiny(tree, jar("yarn.jar", yarn));
            return Names.of(tree, Mappings.INTERMEDIARY, Mappings.NAMED, true);
        }

        @Test
        void idsGetTheirNamesInClassesDescriptorsAndText() throws IOException {
            Names names = names("tiny\t2\t0\tintermediary\tnamed\nc\tnet/minecraft/class_1\tnet/minecraft/Block\n"
                    + "\tf\tI\tfield_2\tsize\n\tm\t()Lnet/minecraft/class_1;\tmethod_3\tself\n");
            assertEquals("net/minecraft/Block", names.ofClass("net/minecraft/class_1"));
            assertEquals("size", names.ofMember("field_2"));
            assertEquals("self()Lnet/minecraft/Block;", names.in("method_3()Lnet/minecraft/class_1;"));
            assertEquals("method_30", names.in("method_30"));
        }

        @Test
        void yarnWithSwappedColumnsIsReadTheRightWay() throws IOException {
            Names names = names("tiny\t2\t0\tintermediary\tnamed\nc\tnet/minecraft/Block\tnet/minecraft/class_1\n"
                    + "\tm\t()Lnet/minecraft/Block;\tself\tmethod_3\n");
            assertEquals("net/minecraft/Block", names.ofClass("net/minecraft/class_1"));
            assertEquals("self", names.ofMember("method_3"));
        }

        @Test
        void mcpNamesComeFromTheirTables() {
            Names names = new Names();
            names.csv("searge,name,side,desc\nfunc_1234_a,getSize,0,\nfield_5_b,size,0,\n");
            assertEquals("getSize", names.ofMember("func_1234_a"));
            assertEquals("size", names.ofMember("field_5_b"));
        }
    }

    @Nested
    class Output {
        @TempDir
        Path dir;

        @Test
        void theSameFilesGiveTheSameJar() throws Exception {
            TreeMap<String, byte[]> files = new TreeMap<>();
            files.put("b.txt", new byte[]{1});
            files.put("a/C.class", new byte[]{2});
            files.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            Path one = dir.resolve("one.jar"), two = dir.resolve("two.jar");
            Jars.write(one, files);
            Thread.sleep(2100);
            Jars.write(two, files);
            assertArrayEquals(Files.readAllBytes(one), Files.readAllBytes(two));
            assertEquals(files.keySet(), Jars.read(one, n -> true).keySet());
        }

        @Test
        void anAnswerCanBeReadAgain() {
            Result r = new Result("1 a@2", List.of(Path.of("/x/game.jar"), Path.of("/x/library.jar")));
            assertEquals(r, Result.parse(r.json(null)));
            assertEquals("/x/s.jar", ((Map<?, ?>) Jsonc.parse(r.json(Path.of("/x/s.jar")))).get("sources"));
        }
    }

    @Nested
    class Together {
        @Test
        void aTaskCanWaitForOneStartedBefore() throws Exception {
            try (Parallel parallel = new Parallel()) {
                var one = parallel.start(() -> 1);
                var two = parallel.start(() -> one.get() + 1);
                assertEquals(2, two.get());
            }
        }

        @Test
        void failuresStayWhatTheyAreAndTheOthersFinish() {
            var finished = new AtomicBoolean();
            var failure = assertThrows(IOException.class, () -> {
                try (Parallel parallel = new Parallel()) {
                    var failing = parallel.start(() -> {
                        throw new IOException("no");
                    });
                    parallel.start(() -> {
                        assertThrows(IOException.class, failing::get);
                        finished.set(true);
                        return null;
                    });
                    failing.get();
                }
            });
            assertEquals("no", failure.getMessage());
            assertTrue(finished.get());
        }
    }

    @Nested
    class Cleaning {
        private static final Instant NOW = Instant.parse("2027-01-31T00:00:00Z");

        @TempDir
        Path dir;

        private Path file(String path, int days) throws IOException {
            return file(path, days, path);
        }

        private Path file(String path, int days, String text) throws IOException {
            Path file = dir.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
            Files.setLastModifiedTime(file, FileTime.from(NOW.minus(Duration.ofDays(days))));
            return file;
        }

        private void dependency(String name, int days, String... jars) throws IOException {
            file("results/" + name + ".json", days, new Result("1", Stream.of(jars).map(Path::of).toList()).json(null));
            file("production/" + name + ".gz", 30);
        }

        private List<String> left() throws IOException {
            try (Stream<Path> all = Files.walk(dir)) {
                return all.filter(f -> !f.equals(dir)).map(f -> dir.relativize(f).toString().replace('\\', '/'))
                        .sorted()
                        .toList();
            }
        }

        @Test
        void aVersionGoesWithWhatOnlyItNeeds() throws IOException {
            dependency("fabric-1", 15, "fabric-1/k/game.jar", "libraries/a/a.jar", "libraries/b/b.jar");
            dependency("fabric-2", 13, "fabric-2/k/game.jar", "libraries/b/b.jar");
            for (String f : List.of("fabric-1/k/game.jar", "fabric-1/k/game-sources.jar", "fabric-2/k/game.jar",
                    "fabric-2/k/game-sources.jar", "libraries/a/a.jar", "libraries/b/b.jar"))
                file(f, 30);
            assertTrue(Unused.inRoot(dir, NOW) > 0);
            assertEquals(List.of("fabric-2", "fabric-2/k", "fabric-2/k/game-sources.jar", "fabric-2/k/game.jar",
                    "libraries", "libraries/b", "libraries/b/b.jar", "production", "production/fabric-2.gz", "results",
                    "results/fabric-2.json"), left());
        }

        @Test
        void whatMayStillBeMadeStays() throws IOException {
            file("libraries/a/a.jar", 0);
            file("libraries/b/.part1/b.jar", 2);
            Unused.inRoot(dir, NOW);
            assertEquals(List.of("libraries", "libraries/a", "libraries/a/a.jar"), left());
        }

        @Test
        void theFilesOfAnArtifactStayTogether() throws IOException {
            file("maven/g/a/1/a-1.jar", 1);
            file("maven/g/a/1/a-1.pom", 30);
            file("maven/g/a/2/a-2.jar", 30);
            file("maven/g/a/2/a-2.pom", 30);
            file("minecraft/1/client.jar", 30);
            file("minecraft/1/server.jar", 1);
            file("in-use.lock", 30);
            Unused.inWork(dir, NOW);
            assertEquals(List.of("in-use.lock", "maven", "maven/g", "maven/g/a", "maven/g/a/1", "maven/g/a/1/a-1.jar",
                    "maven/g/a/1/a-1.pom", "minecraft", "minecraft/1", "minecraft/1/server.jar"), left());
        }

        @Test
        void nothingToCleanIsFine() throws IOException {
            assertEquals(0, Unused.inRoot(dir.resolve("none"), NOW) + Unused.inWork(dir.resolve("none"), NOW));
        }
    }

    @Nested
    class Projects {
        @TempDir
        Path dir;

        private void write(String file, String text) throws IOException {
            Files.createDirectories(dir.resolve(file).getParent());
            Files.writeString(dir.resolve(file), text);
        }

        @Test
        void usesAreReadFromManifestsAndTheLock() throws IOException {
            write("project.jsonc", """
                    { "name": "root", "version": "2.0", "workspace": ["a", "b"] }
                    """);
            write("a/project.jsonc", """
                    { "name": "a", "dev": { "ext:mc-build/paper-1": "latest", "g:a": "1" } }
                    """);
            write("b/project.jsonc", """
                    { "name": "b", "version": "3", "artifactName": "mod", "isolated": true,
                      "dev": { "ext:mc-build/paper-1": { "version": "4" }, "ext:mc-build/forge-1": "5" } }
                    """);
            write("project.lock", """
                    { "packages": { "ext:mc-build/paper-1": { "version": "1.1" } },
                      "isolated": { "b": { "packages": { "ext:mc-build/paper-1": { "version": "4.0" } } } } }
                    """);
            List<Modules.Use> uses = Modules.uses(dir);
            assertEquals(List.of("1.1", "4.0", "5"), uses.stream().map(Modules.Use::version).toList());
            assertEquals(List.of("paper-1", "paper-1", "forge-1"), uses.stream().map(Modules.Use::name).toList());
            assertNull(uses.getLast().locked());
            assertEquals(dir.resolve("a/dist/a-2.0.jar"), uses.getFirst().jar());
            assertEquals(dir.resolve("b/dist/mod-3-bundle.jar"), uses.getLast().bundle());
        }
    }

    @Test
    void progressNamesAFewOfWhatIsRunning() {
        try (var a = Progress.of("a"); var again = Progress.of("a"); var b = Progress.of("b")) {
            assertEquals("a, b", Progress.text());
            try (var c = Progress.of("c"); var d = Progress.of("d")) {
                assertEquals("a, b, c and 1 more", Progress.text());
            }
        }
        assertEquals("", Progress.text());
    }

    @Test
    void anOutlineKeepsMembersButNotWhatTheyDo() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "a/B", null, "java/lang/Object", new String[]{"a/C"});
        var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null);
        method.visitCode();
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 1);
        method.visitEnd();
        ClassNode node = new ClassNode();
        new ClassReader(Classes.withoutCode().apply(writer.toByteArray())).accept(node, 0);
        assertEquals(List.of("a/C"), node.interfaces);
        assertEquals("run", node.methods.getFirst().name);
        assertEquals(0, node.methods.getFirst().instructions.size());
    }

    @Test
    void librariesLoseTheirAnnotationProcessorsAndNothingElse(@TempDir Path dir) throws IOException {
        var files = new TreeMap<String, byte[]>();
        files.put(Jars.PROCESSORS, "a.Processor".getBytes(StandardCharsets.UTF_8));
        files.put("META-INF/services/a.Service", "a.Impl".getBytes(StandardCharsets.UTF_8));
        files.put("a/Processor.class", new byte[]{1});
        Path jar = dir.resolve("in.jar");
        Jars.write(jar, files);
        Path out = dir.resolve("out.jar");
        Jars.copyWithoutProcessors(jar, out);
        assertEquals(
                List.of("META-INF/services/a.Service", "a/Processor.class"),
                List.copyOf(Jars.read(out, n -> true).keySet())
        );
    }

    @Test
    void whatAPlatformExpectsIsTheSameAfterItWasWritten(@TempDir Path dir) throws IOException {
        IMappingProvider names = out -> {
            out.acceptClass("a/Named", "a/class_1");
            out.acceptField(new IMappingProvider.Member("a/Named", "field", "I"), "field_1");
            out.acceptMethod(new IMappingProvider.Member("a/Named", "method", null), "method_1");
        };
        Path file = dir.resolve("names.gz");
        new Production(names, Map.of("Mapping-Namespace", "srg"), true).write(file);
        Production read = Production.read(file);
        assertEquals(Map.of("Mapping-Namespace", "srg"), read.manifest());
        assertTrue(read.mixins());
        Path again = dir.resolve("again.gz");
        read.write(again);
        assertArrayEquals(Files.readAllBytes(file), Files.readAllBytes(again));
        Production.SAME.write(file);
        assertNull(Production.read(file).names());
    }

    @Test
    void resultsHoldWhereTheFolderIsSomewhereElse() {
        Result made = new Result("1", List.of(Path.of("/a/mc-build/x/y.jar")));
        assertEquals(
                List.of(Path.of("/b/mc-build/x/y.jar")),
                made.relativeTo(Path.of("/a/mc-build")).in(Path.of("/b/mc-build")).jars()
        );
    }
}
