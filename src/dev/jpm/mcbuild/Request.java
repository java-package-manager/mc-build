package dev.jpm.mcbuild;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What a project asks for: {@code "ext:mc-build/<platform>-<minecraft>": "<version> <extras>"}.
 *
 * @param platform     such as {@code fabric}
 * @param minecraft    the Minecraft version
 * @param version      the version of the loader or the platform; empty or {@code latest} for the newest
 * @param extras       what was given as {@code name@version}, by name, in order
 * @param repositories the URLs among the extras
 */
record Request(
        String platform,
        String minecraft,
        String version,
        Map<String, String> extras,
        List<String> repositories
) {
    static final String LATEST = "latest";

    /**
     * Reads the name and the version of an {@code ext:} dependency.
     */
    static Request parse(String name, String spec) {
        int dash = name.indexOf('-');
        if (dash <= 0 || dash == name.length() - 1) {
            throw new McBuildException("\"" + name + "\" is not <platform>-<minecraft>, such as fabric-1.21.11");
        }
        String version = LATEST;
        Map<String, String> extras = new LinkedHashMap<>();
        List<String> repositories = new ArrayList<>();
        boolean first = true;
        for (String word : spec.strip().split("\\s+")) {
            int at = word.lastIndexOf('@');
            if (word.startsWith("https://")) repositories.add(word.endsWith("/") ? word : word + "/");
            else if (at > 0 && at < word.length() - 1) extras.put(word.substring(0, at), word.substring(at + 1));
            else if (first && !word.isEmpty() && at < 0) version = word.equals("*") ? LATEST : word;
            else if (!word.isEmpty())
                throw new McBuildException("\"" + word + "\" in \"" + spec + "\" is not a name@version");
            first = false;
        }
        return new Request(name.substring(0, dash), name.substring(dash + 1), version, extras, repositories);
    }

    boolean latest() {
        return version.equals(LATEST);
    }

    /**
     * Whether everything is exact, so that the answer is always the same.
     */
    boolean exact() {
        return !latest() && !extras.containsValue(LATEST);
    }

    Request with(String exact, Map<String, String> exactExtras) {
        return new Request(platform, minecraft, exact, exactExtras, repositories);
    }

    /**
     * The extras that are Maven packages, {@code group:artifact}, by it.
     */
    Map<String, String> packages() {
        Map<String, String> out = new TreeMap<>();
        extras.forEach((k, v) -> {
            if (k.indexOf(':') > 0) out.put(k, v);
        });
        return out;
    }

    /**
     * Fails when there is an extra that is neither a Maven package nor one of {@code known}.
     */
    void allowExtras(String... known) {
        for (String k : extras.keySet()) {
            if (k.indexOf(':') < 0 && !List.of(known).contains(k)) {
                throw new McBuildException(platform + "-" + minecraft + ": \"" + k + "\" is not "
                        + (known.length == 0 ? "" : String.join("@, ", known) + "@ or ") + "group:artifact@version");
            }
        }
    }

    /**
     * The version to write into project.lock, which asks for the same again.
     */
    String spec() {
        StringBuilder out = new StringBuilder(version);
        extras.forEach((k, v) -> out.append(' ').append(k).append('@').append(v));
        repositories.forEach(r -> out.append(' ').append(r));
        return out.toString();
    }
}
