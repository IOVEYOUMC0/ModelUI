package lab.modelui.composer;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Just enough JSON for pack.mcmeta, adapters and reports. Keeps the order of keys. */
public final class Json {
    private final String text;
    private int at,remaining;
    private Runnable check;

    private Json(String text) { this.text = text; }

    public static Object parse(String text) {
        return parse(text,()->{},Integer.MAX_VALUE);
    }

    public static Object parse(String text,Runnable check,int maxValues) {
        Json json = new Json(text.startsWith("\uFEFF") ? text.substring(1) : text);
        json.check=check;
        json.remaining=maxValues;
        Object value = json.value(0);
        json.space();
        if (json.at != json.text.length()) throw json.wrong();
        return value;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(Object value, String what) {
        if (value instanceof Map<?, ?> map) return (Map<String, Object>) map;
        throw new IllegalArgumentException(what + " 应为 JSON 对象");
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Object value, String what) {
        if (value instanceof List<?> list) return (List<Object>) list;
        throw new IllegalArgumentException(what + " 应为 JSON 数组");
    }

    private IllegalArgumentException wrong() { return new IllegalArgumentException("JSON 第 " + (at + 1) + " 个字符附近有误"); }
    private void space() { while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0) ++at; }

    private boolean take(char c) {
        space();
        if (at >= text.length() || text.charAt(at) != c) return false;
        ++at;
        return true;
    }

    private Object value(int depth) {
        if ((remaining & 1023)==0) check.run();
        if (--remaining<0) throw new IllegalArgumentException("JSON value limit");
        if (depth > 200) throw wrong();
        space();
        if (at >= text.length()) throw wrong();
        if (take('{')) {
            Map<String, Object> out = new LinkedHashMap<>();
            if (take('}')) return out;
            do {
                space();
                String key = string();
                if (out.containsKey(key) || !take(':')) throw wrong();
                out.put(key, value(depth + 1));
            } while (take(','));
            if (!take('}')) throw wrong();
            return out;
        }
        if (take('[')) {
            List<Object> out = new ArrayList<>();
            if (take(']')) return out;
            do out.add(value(depth + 1)); while (take(','));
            if (!take(']')) throw wrong();
            return out;
        }
        if (text.charAt(at) == '"') return string();
        int from = at;
        while (at < text.length() && ",]}: \t\r\n".indexOf(text.charAt(at)) < 0) ++at;
        String word = text.substring(from, at);
        return switch (word) {
            case "true" -> true;
            case "false" -> false;
            case "null" -> null;
            default -> {
                try { yield new BigDecimal(word); } catch (NumberFormatException error) { throw wrong(); }
            }
        };
    }

    private String string() {
        if (at >= text.length() || text.charAt(at++) != '"') throw wrong();
        StringBuilder out = new StringBuilder();
        while (true) {
            if (at >= text.length()) throw wrong();
            if ((at & 65535)==0) check.run();
            char c = text.charAt(at++);
            if (c == '"') return out.toString();
            if (c != '\\') { out.append(c); continue; }
            if (at >= text.length()) throw wrong();
            switch (c = text.charAt(at++)) {
                case 'n' -> out.append('\n'); case 't' -> out.append('\t'); case 'r' -> out.append('\r');
                case 'b' -> out.append('\b'); case 'f' -> out.append('\f');
                case 'u' -> {
                    if (at + 4 > text.length()) throw wrong();
                    try { out.append((char) Integer.parseInt(text.substring(at, at + 4), 16)); } catch (NumberFormatException error) { throw wrong(); }
                    at += 4;
                }
                case '"', '\\', '/' -> out.append(c);
                default -> throw wrong();
            }
        }
    }

    public static String write(Object value) {
        StringBuilder out = new StringBuilder();
        write(value, out, "\n");
        return out.append('\n').toString();
    }

    private static void write(Object value, StringBuilder out, String line) {
        switch (value) {
            case null -> out.append("null");
            case Map<?, ?> map -> {
                if (map.isEmpty()) { out.append("{}"); return; }
                String mark = "{";
                for (var entry : map.entrySet()) {
                    quote(entry.getKey().toString(), out.append(mark).append(line).append("  "));
                    write(entry.getValue(), out.append(": "), line + "  ");
                    mark = ",";
                }
                out.append(line).append('}');
            }
            case List<?> list -> {
                boolean flat = list.stream().noneMatch(v -> v instanceof Map || v instanceof List);
                out.append('[');
                for (int i = 0; i < list.size(); ++i) {
                    if (i > 0) out.append(flat ? ", " : ",");
                    if (!flat) out.append(line).append("  ");
                    write(list.get(i), out, line + "  ");
                }
                out.append(flat ? "" : line).append(']');
            }
            case Number number -> out.append(number);
            case Boolean flag -> out.append(flag);
            default -> quote(value.toString(), out);
        }
    }

    private static void quote(String text, StringBuilder out) {
        out.append('"');
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c == '\n') out.append("\\n");
            else if (c < ' ') out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        out.append('"');
    }
}
