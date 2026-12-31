package dev.jpm.mcbuild;

import net.fabricmc.mappingio.tree.MappingTree;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renames what has an id of its own in every version, such as {@code m_1234_}, {@code func_1234_a}, {@code method_1234}
 * or {@code class_1234}: as no two members share one, a name says what it is without looking at the class it is in.
 */
final class Names {
    private static final Pattern MEMBER =
            Pattern.compile("(?:func|field)_\\d+_\\w+|[mf]_\\d+_|(?:method|field|comp)_\\d+");
    private static final Pattern CLASS = Pattern.compile("net/minecraft/class_\\d+(?:\\$class_\\d+)*");

    private final Map<String, String> classes = new HashMap<>();
    private final Map<String, String> members = new HashMap<>();

    /**
     * The names of a tree in one namespace for the ids in another. Classes keep their names unless {@code withClasses}.
     */
    static Names of(MappingTree tree, String from, String to, boolean withClasses) {
        Names out = new Names();
        int f = tree.getNamespaceId(from), t = tree.getNamespaceId(to);
        for (MappingTree.ClassMapping c : tree.getClasses()) {
            if (withClasses) put(out.classes, c.getName(f), c.getName(t));
            for (MappingTree.FieldMapping m : c.getFields()) out.member(m.getName(f), m.getName(t));
            for (MappingTree.MethodMapping m : c.getMethods()) out.member(m.getName(f), m.getName(t));
        }
        return out;
    }

    private static void put(Map<String, String> map, String from, String to) {
        if (from != null && to != null && !from.equals(to)) map.putIfAbsent(from, to);
    }

    void member(String from, String to) {
        if (from != null && MEMBER.matcher(from).matches()) put(members, from, to);
    }

    /**
     * Adds the names of MCP's {@code fields.csv} or {@code methods.csv}: an id and a name in each line.
     */
    void csv(String text) {
        text.lines().skip(1).forEach(line -> {
            String[] p = line.split(",", 3);
            if (p.length > 1) member(p[0], p[1]);
        });
    }

    boolean isEmpty() {
        return classes.isEmpty() && members.isEmpty();
    }

    String ofMember(String name) {
        return members.getOrDefault(name, name);
    }

    String ofClass(String name) {
        return classes.getOrDefault(name, name);
    }

    /**
     * Renames every id in a name, a descriptor or a line of text.
     */
    String in(String text) {
        Matcher classNames = CLASS.matcher(text);
        String out = classNames.replaceAll(r -> Matcher.quoteReplacement(ofClass(r.group())));
        return MEMBER.matcher(out).replaceAll(r -> Matcher.quoteReplacement(ofMember(r.group())));
    }
}
