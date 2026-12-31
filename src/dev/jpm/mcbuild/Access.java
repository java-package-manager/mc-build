package dev.jpm.mcbuild;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.objectweb.asm.Opcodes.ACC_FINAL;
import static org.objectweb.asm.Opcodes.ACC_PRIVATE;
import static org.objectweb.asm.Opcodes.ACC_PROTECTED;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;

/**
 * Changes to the access of classes and members, and interfaces added to classes: Forge's access transformers and
 * Fabric's access wideners and class tweakers. Classes are named with {@code /}.
 */
final class Access {
    private static final int LEVELS = ACC_PUBLIC | ACC_PROTECTED | ACC_PRIVATE;

    /**
     * One change: the least access ({@code ACC_PUBLIC}, {@code ACC_PROTECTED}, 0 for package-private, or
     * {@code ACC_PRIVATE} to keep it), and whether {@code final} is removed (false), added (true) or kept (null).
     */
    record Rule(int level, Boolean isFinal) {
        int apply(int access) {
            int out = rank(level) > rank(access & LEVELS) ? access & ~LEVELS | level : access;
            if (isFinal == null) return out;
            return isFinal ? out | ACC_FINAL : out & ~ACC_FINAL;
        }

        Rule and(Rule other) {
            if (other == null) return this;
            Boolean f = Boolean.FALSE.equals(isFinal) || Boolean.FALSE.equals(other.isFinal)
                    ? Boolean.FALSE
                    : isFinal != null ? isFinal : other.isFinal;
            return new Rule(rank(level) >= rank(other.level) ? level : other.level, f);
        }

        private static int rank(int level) {
            return switch (level) {
                case ACC_PUBLIC -> 3;
                case ACC_PROTECTED -> 2;
                case ACC_PRIVATE -> 0;
                default -> 1;
            };
        }
    }

    private final Map<String, Rule> classes = new HashMap<>();
    private final Map<String, Map<String, Rule>> members = new HashMap<>();
    private final Map<String, Set<String>> interfaces = new HashMap<>();

    boolean isEmpty() {
        return classes.isEmpty() && members.isEmpty() && interfaces.isEmpty();
    }

    /**
     * Whether anything changes about a class file.
     */
    boolean changes(String owner) {
        return classes.containsKey(owner) || members.containsKey(owner) || interfaces.containsKey(owner);
    }

    int ofClass(String name, int access) {
        Rule r = classes.get(name);
        return r == null ? access : r.apply(access);
    }

    int ofField(String owner, String name, int access) {
        return member(owner, name, "*", access);
    }

    int ofMethod(String owner, String name, String desc, int access) {
        return member(owner, name + desc, "*()", access);
    }

    private int member(String owner, String key, String all, int access) {
        Map<String, Rule> rules = members.getOrDefault(owner, Map.of());
        Rule one = rules.get(key), every = rules.get(all);
        Rule rule = one == null ? every : one.and(every);
        return rule == null ? access : rule.apply(access);
    }

    /**
     * The interfaces added to a class, as {@code name} or {@code name<signature>}.
     */
    Set<String> interfacesOf(String owner) {
        return interfaces.getOrDefault(owner, Set.of());
    }

    void addInterface(String owner, String added) {
        interfaces.computeIfAbsent(owner, k -> new LinkedHashSet<>()).add(added);
    }

    private void addClass(String name, Rule rule) {
        classes.merge(name, rule, Rule::and);
    }

    private void addMember(String owner, String key, Rule rule) {
        members.computeIfAbsent(owner, k -> new HashMap<>()).merge(key, rule, Rule::and);
    }

    /**
     * Adds the rules of an access transformer, such as {@code public-f net.minecraft.Foo bar(I)V # why}.
     */
    void transformer(String text) {
        for (String raw : text.lines().toList()) {
            int comment = raw.indexOf('#');
            String line = (comment < 0 ? raw : raw.substring(0, comment)).strip();
            if (line.isEmpty()) continue;
            String[] p = line.split("\\s+");
            if (p.length < 2) throw new McBuildException("Not an access transformer: " + raw);
            String modifier = p[0], level = modifier.replaceAll("[-+]f$", "");
            Boolean isFinal = modifier.endsWith("-f") ? Boolean.FALSE : modifier.endsWith("+f") ? Boolean.TRUE : null;
            Rule rule = new Rule(switch (level) {
                case "public" -> ACC_PUBLIC;
                case "protected" -> ACC_PROTECTED;
                case "default" -> 0;
                case "private" -> ACC_PRIVATE;
                default -> throw new McBuildException("Not an access transformer: " + raw);
            }, isFinal);
            String owner = p[1].replace('.', '/');
            if (p.length == 2) addClass(owner, rule);
            else addMember(owner, String.join("", List.of(p).subList(2, p.length)), rule);
        }
    }

    /**
     * Adds the rules of an access widener or class tweaker that also apply to the mods that depend on it (the
     * {@code transitive-} ones), its names mapped by {@code names}.
     */
    void widener(String text, UnaryOperator<String> names) {
        boolean header = true;
        for (String raw : text.lines().toList()) {
            int comment = raw.indexOf('#');
            String line = (comment < 0 ? raw : raw.substring(0, comment)).strip();
            if (line.isEmpty()) continue;
            if (header) {
                header = false;
                continue;
            }
            String[] p = line.split("\\s+");
            if (!p[0].startsWith("transitive-") || p.length < 3) continue;
            String kind = p[0].substring("transitive-".length());
            if (kind.equals("inject-interface")) {
                addInterface(names.apply(p[1]), names.apply(p[2]));
                continue;
            }
            Rule rule = switch (kind) {
                case "accessible" -> new Rule(ACC_PUBLIC, null);
                case "extendable" -> new Rule(p[1].equals("class") ? ACC_PUBLIC : ACC_PROTECTED, false);
                case "mutable" -> new Rule(ACC_PRIVATE, false);
                default -> null;
            };
            if (rule == null) continue;
            String owner = names.apply(p[2]);
            if (p[1].equals("class")) {
                addClass(owner, rule);
                continue;
            }
            if (p.length < 5) continue;
            addMember(owner, p[1].equals("field") ? names.apply(p[3]) : names.apply(p[3]) + names.apply(p[4]), rule);
            if (!kind.equals("mutable"))
                addClass(owner, new Rule(ACC_PUBLIC, kind.equals("extendable") ? false : null));
        }
    }
}
