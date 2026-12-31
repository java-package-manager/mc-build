package dev.jpm.mcbuild;

import dev.jpm.api.json.Jsonc;

import java.util.List;
import java.util.Map;

/**
 * Reads values out of parsed JSON objects, where one that is missing is null or empty.
 */
final class Json {
    private Json() {
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parse(String text) {
        return (Map<String, Object>) Jsonc.parse(text);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object parent, String key) {
        Object v = parent instanceof Map<?, ?> m ? m.get(key) : null;
        return v instanceof Map<?, ?> ? (Map<String, Object>) v : Map.of();
    }

    static List<?> list(Object parent, String key) {
        return parent instanceof Map<?, ?> m && m.get(key) instanceof List<?> l ? l : List.of();
    }

    static List<String> strings(Object parent, String key) {
        return list(parent, key).stream().map(String::valueOf).toList();
    }

    static String string(Object parent, String key) {
        return parent instanceof Map<?, ?> m && m.get(key) instanceof String s ? s : null;
    }
}
