package dev.jpm.mcbuild;

import dev.jpm.api.json.Jsonc;
import net.fabricmc.tinyremapper.IMappingProvider;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * What a platform expects of the jars it loads.
 *
 * @param names    from the names a mod is compiled with to those the platform runs with, or null when they are the same
 * @param manifest the attributes that tell the platform about it, and mc-build that a jar has them already
 * @param mixins   whether the manifest has to name the Mixin configurations, as nothing else does
 */
record Production(IMappingProvider names, Map<String, String> manifest, boolean mixins) {
    static final Production SAME = new Production(null, Map.of(), false);

    /**
     * What the platform of a request with an exact version expects. It is kept in a file, as what it is found out from
     * is large and not kept in CI.
     */
    static Production of(Request request) throws IOException {
        return of(request, () -> make(request));
    }

    /**
     * The same for a platform that is at hand, made by {@code maker} when it is not kept yet.
     */
    static Production of(Request request, Parallel.Task<Production> maker) throws IOException {
        String name = request.platform() + "-" + request.minecraft();
        String path = "production/" + name + "-" + Store.key(name, request.spec()) + ".gz";
        return read(Store.once(path, target -> maker.get().write(target)));
    }

    private static Production make(Request request) throws IOException {
        return switch (request.platform()) {
            case "fabric" -> Fabric.of(request).production();
            case "forge", "neoforge" -> Forge.of(request).production();
            default -> Paper.provides(request.platform()) ? Paper.production(request) : SAME;
        };
    }

    /**
     * Writes a line with all but the names, and one for each of those.
     */
    void write(Path file) throws IOException {
        Map<String, Object> head = new LinkedHashMap<>();
        head.put("manifest", manifest);
        head.put("mixins", mixins);
        head.put("names", names != null);
        try (BufferedWriter out = new BufferedWriter(
                new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(file)), StandardCharsets.UTF_8)
        )) {
            out.write(Jsonc.write(head).replaceAll("\\R\\s*", "") + "\n");
            if (names != null) names.load(new Writer(out));
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /**
     * Reads the first line. The names, which are large and not needed for a jar that is finished, are read when they are
     * asked for.
     */
    static Production read(Path file) throws IOException {
        try (BufferedReader in = lines(file)) {
            Map<String, Object> head = Json.parse(in.readLine());
            Map<String, String> manifest = new LinkedHashMap<>();
            Json.object(head, "manifest").forEach((k, v) -> manifest.put(k, String.valueOf(v)));
            boolean named = Boolean.TRUE.equals(head.get("names"));
            return new Production(
                    named ? out -> names(file, out) : null,
                    manifest,
                    Boolean.TRUE.equals(head.get("mixins"))
            );
        }
    }

    private static BufferedReader lines(Path file) throws IOException {
        return new BufferedReader(
                new InputStreamReader(new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8)
        );
    }

    private static void names(Path file, IMappingProvider.MappingAcceptor out) {
        try (BufferedReader in = lines(file)) {
            in.lines().skip(1).forEach(l -> accept(l.split("\t", -1), out));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void accept(String[] line, IMappingProvider.MappingAcceptor out) {
        if (line[0].equals("c")) {
            out.acceptClass(line[1], line[2]);
            return;
        }
        var member = new IMappingProvider.Member(line[1], line[2], line[3].isEmpty() ? null : line[3]);
        if (line[0].equals("f")) out.acceptField(member, line[4]);
        else out.acceptMethod(member, line[4]);
    }

    /**
     * Writes names as lines: classes, and fields and methods with their owner and descriptor.
     */
    private record Writer(BufferedWriter out) implements IMappingProvider.MappingAcceptor {
        @Override
        public void acceptClass(String from, String to) {
            line("c", from, to);
        }

        @Override
        public void acceptMethod(IMappingProvider.Member method, String to) {
            line("m", method.owner, method.name, method.desc == null ? "" : method.desc, to);
        }

        @Override
        public void acceptField(IMappingProvider.Member field, String to) {
            line("f", field.owner, field.name, field.desc == null ? "" : field.desc, to);
        }

        @Override
        public void acceptMethodArg(IMappingProvider.Member method, int index, String to) {
        }

        @Override
        public void acceptMethodVar(IMappingProvider.Member method, int index, int start, int asm, String to) {
        }

        private void line(String... parts) {
            try {
                out.write(String.join("\t", parts) + "\n");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
