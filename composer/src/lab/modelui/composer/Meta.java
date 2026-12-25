package lab.modelui.composer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** pack.mcmeta with the overlay rules of the 26.3 client. One wrong entry there and the client refuses the whole pack. */
final class Meta {
    static final String PATH = "pack.mcmeta";
    private static final int LAST_OLD = 64;     // up to here versions had no minor number and used "formats"

    private record Format(int major, int minor) implements Comparable<Format> {
        @Override public int compareTo(Format o) { return major != o.major ? Integer.compare(major, o.major) : Integer.compare(minor, o.minor); }
    }
    private record Entry(String directory, Format min, Format max, int[] formats) {
        int oldest() { return Math.min(min == null ? Integer.MAX_VALUE : min.major, formats == null ? Integer.MAX_VALUE : formats[0]); }
    }

    private final Map<String, Object> json;

    private Meta(Map<String, Object> json) { this.json = json; }

    static Meta parse(byte[] data) { return new Meta(Json.object(Json.parse(new String(data, StandardCharsets.UTF_8)), PATH)); }

    static byte[] fresh(String description, Adapter adapter) {
        Map<String, Object> pack = new LinkedHashMap<>();
        pack.put("description", description);
        pack.put("min_format", List.of(adapter.major, adapter.minor));
        pack.put("max_format", List.of(adapter.major, adapter.minor));
        return Json.write(Map.of("pack", pack)).getBytes(StandardCharsets.UTF_8);
    }

    byte[] bytes() { return Json.write(json).getBytes(StandardCharsets.UTF_8); }

    private List<Object> rows() {
        Object section = json.get("overlays");
        if (section == null) return List.of();
        Object entries = Json.object(section, "overlays").get("entries");
        if (entries == null) throw new IllegalArgumentException("overlays 缺少 entries");
        return Json.list(entries, "overlays.entries");
    }

    private List<Entry> entries() {
        List<Entry> out = new ArrayList<>();
        for (Object row : rows()) {
            Map<String, Object> e = Json.object(row, "overlay");
            if (!(e.get("directory") instanceof String directory) || !directory.matches("[-_a-zA-Z0-9.]+")) throw new IllegalArgumentException("overlay 的 directory 无效");
            out.add(new Entry(directory, format(e.get("min_format"), 0), format(e.get("max_format"), Integer.MAX_VALUE), range(e.get("formats"))));
        }
        return out;
    }

    private static int number(Object value) {
        if (value instanceof Integer n) return n;
        if (value instanceof BigDecimal n) return n.intValueExact();
        throw new IllegalArgumentException("版本号应为整数");
    }

    private static Format format(Object value, int minor) {
        if (value == null) return null;
        if (!(value instanceof List<?> list)) return new Format(number(value), minor);
        if (list.isEmpty()) throw new IllegalArgumentException("版本号为空");
        return new Format(number(list.get(0)), list.size() > 1 ? number(list.get(1)) : minor);
    }

    private static int[] range(Object value) {
        if (value == null) return null;
        if (value instanceof List<?> list && list.size() == 2) return new int[] {number(list.get(0)), number(list.get(1))};
        if (value instanceof Map<?, ?> map) return new int[] {number(map.get("min_inclusive")), number(map.get("max_inclusive"))};
        int one = number(value);
        return new int[] {one, one};
    }

    /** Why the client would refuse the overlays, null when it takes them. */
    String broken() {
        try {
            List<Entry> entries = entries();
            boolean old = entries.stream().anyMatch(e -> e.oldest() <= LAST_OLD);
            for (Entry e : entries) {
                String name = "overlay " + e.directory + " ";
                if (e.min == null && e.max == null && e.formats == null) continue;
                if (e.formats != null && e.formats[0] > e.formats[1]) return name + "的 formats 下限大于上限";
                if ((e.min == null) != (e.max == null)) return name + "的 min_format 与 max_format 必须成对出现";
                if (old && e.formats == null) return name + "缺少 formats，只要有一个 overlay 支持 " + LAST_OLD + " 以下的格式，所有 overlay 都要写";
                if (e.min == null) {
                    if (e.formats[1] > LAST_OLD) return name + "支持新版本，但没有 min_format 和 max_format";
                    continue;
                }
                if (e.min.compareTo(e.max) > 0) return name + "的 min_format 大于 max_format";
                if (!old && e.formats != null) return name + "的 formats 已废弃，应删除";
                if (old && (e.formats[0] != e.min.major || e.formats[1] != e.max.major && e.formats[1] != LAST_OLD)) return name + "的 formats 与 min_format、max_format 不一致";
            }
            return null;
        } catch (IllegalArgumentException | ArithmeticException error) {
            return "overlays 无法解析，" + error.getMessage();
        }
    }

    /** Overlays which the client puts over the pack, in its order. */
    List<String> active(Adapter adapter) {
        Format now = new Format(adapter.major, adapter.minor);
        return entries().stream().filter(e -> e.min != null && e.max != null && e.min.compareTo(now) <= 0 && e.max.compareTo(now) >= 0).map(Entry::directory).toList();
    }

    /** Whether the pack says it supports the client. Without that the player sees a warning but can still load it. */
    boolean supports(Adapter adapter) {
        try {
            Map<String, Object> pack = Json.object(json.get("pack"), "pack");
            Format min = format(pack.get("min_format"), 0), max = format(pack.get("max_format"), Integer.MAX_VALUE), now = new Format(adapter.major, adapter.minor);
            return min != null && max != null && min.compareTo(now) <= 0 && max.compareTo(now) >= 0;
        } catch (IllegalArgumentException | ArithmeticException error) {
            return false;
        }
    }

    /** Whether a client which knows only "formats" may load this pack. */
    private boolean old() {
        try {
            Map<String, Object> pack = Json.object(json.get("pack"), "pack");
            Format min = format(pack.get("min_format"), 0);
            int[] range = range(pack.get("supported_formats")), one = range(pack.get("pack_format"));
            return Math.min(min == null ? Integer.MAX_VALUE : min.major, Math.min(range == null ? Integer.MAX_VALUE : range[0], one == null ? Integer.MAX_VALUE : one[0])) <= LAST_OLD;
        } catch (IllegalArgumentException | ArithmeticException error) {
            return false;
        }
    }

    boolean has(String directory) { return entries().stream().anyMatch(e -> e.directory.equals(directory)); }

    boolean last(String directory) {
        List<Entry> entries = entries();
        return !entries.isEmpty() && entries.getLast().directory.equals(directory);
    }

    /**
     * A copy without the overlay, and with it again at the end when an adapter is given. Clients up to format 64 refuse a pack with
     * an entry without "formats", newer ones refuse "formats" unless some entry is for an old client. So a pack for both gets
     * one more entry, for a folder which does not exist.
     */
    Meta with(String directory, Adapter adapter) {
        String none = directory + "_none";
        List<Object> rows = new ArrayList<>(rows());
        rows.removeIf(row -> directory.equals(Json.object(row, "overlay").get("directory")) || none.equals(Json.object(row, "overlay").get("directory")));
        Map<String, Object> out = new LinkedHashMap<>(json);
        if (adapter != null) {
            boolean old = entries().stream().anyMatch(e -> !e.directory.equals(directory) && !e.directory.equals(none) && e.oldest() <= LAST_OLD);
            if (!old && rows.isEmpty() && old()) {
                old = true;
                Map<String, Object> first = new LinkedHashMap<>();
                first.put("directory", none);
                first.put("min_format", LAST_OLD);
                first.put("max_format", LAST_OLD);
                first.put("formats", List.of(LAST_OLD, LAST_OLD));
                rows.add(first);
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("directory", directory);
            entry.put("min_format", List.of(adapter.major, adapter.minor));
            entry.put("max_format", List.of(adapter.major, adapter.minor));
            if (old) entry.put("formats", List.of(adapter.major, adapter.major));
            rows.add(entry);
        }
        if (rows.isEmpty()) out.remove("overlays");
        else {
            Map<String, Object> section = new LinkedHashMap<>(json.get("overlays") == null ? Map.of() : Json.object(json.get("overlays"), "overlays"));
            section.put("entries", rows);
            out.put("overlays", section);
        }
        return new Meta(out);
    }
}
