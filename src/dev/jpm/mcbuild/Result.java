package dev.jpm.mcbuild;

import dev.jpm.api.json.Jsonc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What an {@code ext:} dependency is made of.
 *
 * @param version the exact version, which asks for the same again
 * @param jars    the game first, then its libraries
 */
record Result(String version, List<Path> jars) {
    /**
     * The answer jpm reads, with the sources when there are any.
     */
    String json(Path sources) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", version);
        out.put("jars", jars.stream().map(Path::toString).toList());
        if (sources != null) out.put("sources", sources.toString());
        return Jsonc.write(out);
    }

    static Result parse(String json) {
        Map<String, Object> m = Json.parse(json);
        return new Result(Json.string(m, "version"), Json.strings(m, "jars").stream().map(Path::of).toList());
    }

    /**
     * The same with paths that also hold where the folder is somewhere else, as it can be in CI.
     */
    Result relativeTo(Path folder) {
        return new Result(version, jars.stream().map(folder::relativize).toList());
    }

    /**
     * Undoes {@link #relativeTo}.
     */
    Result in(Path folder) {
        return new Result(version, jars.stream().map(folder::resolve).toList());
    }

    boolean exists() {
        return jars.stream().allMatch(Files::isRegularFile);
    }
}
