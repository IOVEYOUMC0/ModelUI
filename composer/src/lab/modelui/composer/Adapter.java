package lab.modelui.composer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** What one client version offers and what the renderer needs from it. Read from adapters/&lt;version&gt;.json. */
public final class Adapter {
    /** bind is the LAB_ macro which can carry another name, empty when the code uses the name directly. */
    record Need(String bind, String type, String name, String source, int location) { }
    record Range(String bind, int slots, int preferred) { }
    record Share(List<Need> values, Range otherwise) { }
    record Stage(String entry, List<Need> attributes, List<Need> outputs, List<Need> inputs, List<Need> members, List<Need> functions) { }
    record Variant(String name, Map<String, String> defines) { }
    record Program(String name, String carrier, List<Variant> variants, Stage vertex, Stage fragment, List<Range> own, List<Share> share) {
        Stage stage(boolean vertexStage) { return vertexStage ? vertex : fragment; }
    }

    /** Names, slots and tolerated findings which somebody worked out for one particular shader. */
    record Override(Map<String, String> vertex, Map<String, String> fragment, Map<String, Integer> locations, Set<String> accept) {
        static final Override NONE = new Override(Map.of(), Map.of(), Map.of(), Set.of());
        Map<String, String> stage(boolean vertexStage) { return vertexStage ? vertex : fragment; }
    }

    final String client, overlay;
    final int major, minor, locations;
    final Need atlas;
    final Map<String, Program> programs = new LinkedHashMap<>();
    private Map<String, Override> overrides = Map.of();

    private Adapter(Map<String, Object> json) {
        client = (String) json.get("client");
        overlay = (String) json.get("overlay");
        locations = number(json.get("locations"));
        List<Object> format = Json.list(json.get("pack_format"), "pack_format");
        major = number(format.get(0));
        minor = number(format.get(1));
        atlas = need(json.get("atlas"));
        Json.object(json.get("programs"), "programs").forEach((name, value) -> {
            Map<String, Object> row = Json.object(value, name);
            List<Variant> variants = new ArrayList<>();
            for (Object item : Json.list(row.get("variants"), "variants")) {
                Map<String, Object> variant = Json.object(item, "variant");
                Map<String, String> defines = new LinkedHashMap<>();
                Json.object(variant.get("defines"), "defines").forEach((k, v) -> defines.put(k, v.toString()));
                variants.add(new Variant((String) variant.get("name"), defines));
            }
            List<Range> own = new ArrayList<>();
            for (Object item : Json.list(row.get("own"), "own")) own.add(range(item));
            List<Share> share = new ArrayList<>();
            for (Object item : Json.list(row.get("share"), "share")) {
                Map<String, Object> part = Json.object(item, "share");
                share.add(new Share(needs(part.get("values")), range(part.get("else"))));
            }
            programs.put(name, new Program(name, (String) row.get("carrier"), variants, stage(row.get("vertex")), stage(row.get("fragment")), own, share));
        });
    }

    /** The adapter of a client version, null when this composer does not know it. */
    public static Adapter of(String client) {
        try (InputStream in = Adapter.class.getResourceAsStream("/adapters/" + client + ".json")) {
            return in == null ? null : new Adapter(Json.object(Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)), client));
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    Override override(String program) { return overrides.getOrDefault(program, Override.NONE); }

    /** Adds a file written by hand for one third-party shader. */
    public Adapter with(String text) {
        Map<String, Object> json = Json.object(Json.parse(text), "专用适配器");
        if (!client.equals(json.get("client"))) throw new IllegalArgumentException("专用适配器写给 " + json.get("client") + "，当前为 " + client);
        Map<String, Override> found = new LinkedHashMap<>(overrides);
        Json.object(json.get("programs"), "programs").forEach((name, value) -> {
            if (!programs.containsKey(name)) throw new IllegalArgumentException("专用适配器里的程序 " + name + " 不存在，可用 " + programs.keySet());
            Map<String, Object> row = Json.object(value, name);
            for (String key : row.keySet()) {
                if (!Set.of("vertex", "fragment", "locations", "accept").contains(key)) throw new IllegalArgumentException("专用适配器里的未知设置 " + name + "." + key);
            }
            Map<String, Integer> slots = new LinkedHashMap<>();
            Json.object(row.getOrDefault("locations", Map.of()), "locations").forEach((k, v) -> slots.put(k, number(v)));
            Set<String> accept = new HashSet<>();
            for (Object code : Json.list(row.getOrDefault("accept", List.of()), "accept")) accept.add(code.toString());
            if (found.put(name, new Override(defines(row.get("vertex")), defines(row.get("fragment")), slots, accept)) != null) throw new IllegalArgumentException("两个专用适配器都处理 " + name);
        });
        overrides = found;
        return this;
    }

    private static Map<String, String> defines(Object value) {
        Map<String, String> out = new LinkedHashMap<>();
        if (value != null) Json.object(value, "define").forEach((name, text) -> {
            if (!name.matches("LAB_[A-Z_]+(\\([a-z](,[a-z])*\\))?")) throw new IllegalArgumentException("专用适配器只能定义 LAB_ 开头的绑定，收到 " + name);
            if (text.toString().indexOf('\n') >= 0) throw new IllegalArgumentException("绑定 " + name + " 含换行");
            out.put(name, text.toString());
        });
        return out;
    }

    private static int number(Object value) { return ((Number) value).intValue(); }
    private static Range range(Object value) {
        List<Object> row = Json.list(value, "range");
        return new Range((String) row.get(0), number(row.get(1)), row.size() > 2 ? number(row.get(2)) : -1);
    }

    private static Need need(Object value) {
        List<Object> row = Json.list(value, "need");
        Object last = row.size() > 3 ? row.get(3) : null;
        return new Need((String) row.get(0), (String) row.get(1), (String) row.get(2), last instanceof String s ? s : "", last instanceof Number n ? n.intValue() : -1);
    }

    private static List<Need> needs(Object value) {
        List<Need> out = new ArrayList<>();
        if (value != null) for (Object item : Json.list(value, "needs")) out.add(need(item));
        return out;
    }

    private static Stage stage(Object value) {
        Map<String, Object> row = Json.object(value, "stage");
        List<Need> functions = new ArrayList<>();
        if (row.get("functions") != null) for (Object item : Json.list(row.get("functions"), "functions")) {
            List<Object> f = Json.list(item, "function");
            functions.add(new Need("", (String) f.get(0), (String) f.get(1), (String) f.get(2), -1));
        }
        return new Stage((String) row.get("entry"), needs(row.get("attributes")), needs(row.get("outputs")), needs(row.get("inputs")), needs(row.get("members")), functions);
    }
}
