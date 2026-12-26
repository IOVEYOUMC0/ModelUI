package lab.modelui.composer;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Finds the shaders which a 26.3 client would really use, puts the renderer into them and returns a plan. Nothing is
 * written before the whole plan is known, and the files of the pack itself are only read.
 */
public final class Composer {
    /** Our files live in an overlay of their own. This file in it remembers what was written. */
    static final String RECORD = "modelui.json";
    private static final String CORE = "assets/minecraft/shaders/";

    private final Module module;
    private final Adapter adapter;
    private final Shaderc compiler;

    /** The compiler may be null, then the report says that nothing was compiled. */
    public Composer(Module module, List<String> overrides, Shaderc compiler) {
        this.module = module;
        this.compiler = compiler;
        adapter = Adapter.of(module.client());
        if (adapter == null) throw new IllegalArgumentException("合成器没有客户端 " + module.client() + " 的适配器");
        for (String text : overrides) adapter.with(text);
    }

    Adapter adapter() { return adapter; }

    /** The files of a pack the way the client sees them, without our own overlay. */
    private record View(Path root, List<String> layers, Report report) {
        String read(String path) throws IOException {
            String layer = where(path);
            if (layer == null) return null;
            byte[] data = Files.readAllBytes(root.resolve(layer + path));
            try {
                return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString();
            } catch (CharacterCodingException error) {
                report.general.add(Problem.warning("encoding", layer + path, "不是 UTF-8 文本，读不出的字符已按客户端的做法换成 \uFFFD", "把文件另存为 UTF-8"));
                return new String(data, StandardCharsets.UTF_8);
            }
        }

        String where(String path) {
            for (int i = layers.size(); --i >= 0; ) if (Files.isRegularFile(root.resolve(layers.get(i) + path))) return layers.get(i);
            return null;
        }
    }

    /** The renderer on plain vanilla shaders, as files of a complete pack. */
    public Plan standalone() throws IOException {
        Report report = new Report("Standalone  " + adapter.client + " 原版着色器");
        Map<String, byte[]> files = new TreeMap<>(module.assets);
        compose(null, report).forEach((name, text) -> files.put(CORE + name, Shaderc.utf8(text)));
        files.put(Meta.PATH, Meta.fresh("ModelUI-Lab · " + adapter.client, adapter));
        return new Plan(report, report.failed() ? null : files, List.of(), true);
    }

    /** What has to change in a pack. The path may lie in a ZIP or in memory. */
    public Plan inject(Path root, boolean partial) throws IOException {
        Report report = new Report("Inject  " + root.toAbsolutePath());
        Path meta = root.resolve(Meta.PATH);
        if (!Files.isRegularFile(meta)) {
            report.general.add(Problem.error("mcmeta", Meta.PATH, "资源包没有 pack.mcmeta", "检查选中的是不是资源包的最外层"));
            return new Plan(report, null, List.of(), false);
        }
        byte[] now = Files.readAllBytes(meta);
        Record old = record(root, report);
        if (report.failed()) return new Plan(report, null, List.of(), false);
        boolean restorable = old != null && Injector.digest(now).equals(old.written);
        Meta before;
        boolean leftover;       // our entry without our folder
        try {
            leftover = old == null && Meta.parse(now).has(adapter.overlay);
            before = restorable ? Meta.parse(old.original) : Meta.parse(now).with(adapter.overlay, null);
        } catch (IllegalArgumentException error) {
            report.general.add(Problem.error("mcmeta", Meta.PATH, "无法解析，" + error.getMessage(), "先修好 pack.mcmeta"));
            return new Plan(report, null, List.of(), false);
        }
        String broken = before.broken();
        if (broken != null) {
            report.general.add(Problem.error("mcmeta", Meta.PATH, broken, "26.3 会拒绝加载整个资源包，先修好这一处"));
            return new Plan(report, null, List.of(), false);
        }
        if (!before.supports(adapter)) report.general.add(Problem.warning("mcmeta", Meta.PATH, "没有声明支持 " + adapter.client + "，玩家会看到版本不符的提示",
            "min_format 与 max_format 应包含 " + adapter.major + "." + adapter.minor));

        List<String> layers = new ArrayList<>(List.of(""));
        for (String name : before.active(adapter)) if (!name.equals(adapter.overlay)) layers.add(name + "/");
        View view = new View(root, layers, report);
        Map<String, String> texts = compose(view, report);
        if (partial && (!texts.containsKey("core/item.vsh") || !texts.containsKey("core/rendertype_outline.vsh"))) {
            texts.keySet().removeIf(k -> !k.startsWith("core/text."));
            report.rows.replaceAll(row -> row.program().equals("core/text") || !row.composed() ? row :
                new Report.Row(row.program(), row.origins(), row.bindings(), List.of(Problem.warning("dependency",
                    row.program(), "物品与描边管线必须一起接入", "修复另一条管线后重试")), false));
        }
        if (texts.isEmpty() || report.failed() && !partial) return new Plan(report, null, List.of(), false);

        String home = adapter.overlay + "/";
        Map<String, byte[]> files = new TreeMap<>();
        texts.forEach((name, text) -> files.put(home + CORE + name, Shaderc.utf8(text)));
        for (var asset : module.assets.entrySet()) {
            if (!texts.containsKey("core/item.vsh") && (asset.getKey().startsWith("assets/modelui/items/")
                || asset.getKey().startsWith("assets/modelui/models/"))) continue;
            String layer = view.where(asset.getKey());
            // The pack may already carry the models, for instance when a server merged the module on its own.
            if (layer == null || !java.util.Arrays.equals(Files.readAllBytes(root.resolve(layer + asset.getKey())), asset.getValue())) files.put(home + asset.getKey(), asset.getValue());
        }
        byte[] changed = before.with(adapter.overlay, adapter).bytes(), original = restorable ? old.original : old == null && !leftover ? now : before.bytes();
        broken = Meta.parse(changed).broken();
        if (broken != null) throw new IllegalStateException("合成器写出了无效的 pack.mcmeta，" + broken);
        if (old != null) for (var file : files.entrySet()) {
            Path one = root.resolve(file.getKey());
            if (!old.files.containsKey(file.getKey()) && Files.isRegularFile(one) && !java.util.Arrays.equals(Files.readAllBytes(one), file.getValue())) {
                report.general.add(Problem.error("modified", file.getKey(), "这里有一个不是合成器写入的文件，继续会覆盖它", "把它移到资源包自己的文件里，或先备份再删除"));
            }
        }
        if (report.general.stream().anyMatch(p -> p.level() == Problem.Level.ERROR)) return new Plan(report, null, List.of(), false);
        if (!java.util.Arrays.equals(new String(original, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8), original)) {
            report.general.add(Problem.warning("encoding", Meta.PATH, "不是 UTF-8 文本，写入后读不出的字符会变成 \uFFFD。移除接入时恢复原来的内容", "先把它另存为 UTF-8"));
        }
        files.put(home + RECORD, record(original, changed, files, report));
        files.put(Meta.PATH, changed);
        List<String> stale = old == null ? List.of() : old.files.keySet().stream().filter(name -> !files.containsKey(name)).toList();
        return new Plan(report, files, stale, false);
    }

    /** Takes an earlier injection out again. The pack is then the same as before, byte for byte unless pack.mcmeta was edited since. */
    public Plan remove(Path root) throws IOException {
        Report report = new Report("Remove  " + root.toAbsolutePath());
        report.compile = "不需要";
        Record old = record(root, report);
        if (old == null && !report.failed()) {
            // The folder is gone, but its entry stayed behind.
            Path file = root.resolve(Meta.PATH);
            Meta meta = null;
            try {
                if (Files.isRegularFile(file)) meta = Meta.parse(Files.readAllBytes(file));
                if (meta != null && meta.has(adapter.overlay)) {
                    report.general.add(Problem.note("mcmeta", Meta.PATH, adapter.overlay + " 文件夹已经不在，只删除它的 overlay 条目"));
                    return new Plan(report, new TreeMap<>(Map.of(Meta.PATH, meta.with(adapter.overlay, null).bytes())), List.of(), false);
                }
            } catch (IllegalArgumentException ignored) { }
            report.general.add(Problem.error("record", adapter.overlay, "这个资源包没有接入 ModelUI", ""));
        }
        if (report.failed()) return new Plan(report, null, List.of(), false);
        byte[] now = Files.readAllBytes(root.resolve(Meta.PATH));
        boolean restorable = Injector.digest(now).equals(old.written);
        if (!restorable) report.general.add(Problem.note("mcmeta", Meta.PATH, "接入后被改过，只删除 ModelUI 的 overlay 条目"));
        byte[] meta = restorable ? old.original : Meta.parse(now).with(adapter.overlay, null).bytes();
        List<String> stale = new ArrayList<>(old.files.keySet());
        stale.add(adapter.overlay + "/" + RECORD);
        return new Plan(report, new TreeMap<>(Map.of(Meta.PATH, meta)), stale, false);
    }

    /** Checks the shaders which the client would load from this pack as they are, for packs which were merged by hand. */
    public Report verify(Path root) throws IOException {
        Report report = new Report("Verify  " + root.toAbsolutePath());
        report.good = "通过";
        report.bad = "未通过";
        Path meta = root.resolve(Meta.PATH);
        if (!Files.isRegularFile(meta)) {
            report.general.add(Problem.error("mcmeta", Meta.PATH, "资源包没有 pack.mcmeta", "检查选中的是不是资源包的最外层"));
            return report;
        }
        Meta header;
        try {
            header = Meta.parse(Files.readAllBytes(meta));
        } catch (IllegalArgumentException error) {
            report.general.add(Problem.error("mcmeta", Meta.PATH, "无法解析，" + error.getMessage(), "先修好 pack.mcmeta"));
            return report;
        }
        if (header.broken() != null) report.general.add(Problem.error("mcmeta", Meta.PATH, header.broken(), "26.3 会拒绝加载整个资源包，先修好这一处"));
        List<String> layers = new ArrayList<>(List.of(""));
        for (String name : header.active(adapter)) layers.add(name + "/");
        View view = new View(root, layers, report);
        List<IOException> trouble = new ArrayList<>();
        Preprocessor.Includes source = includes(view, true, trouble);
        int compiled = 0;
        for (Adapter.Program program : adapter.programs.values()) {
            Map<String, String> origins = new LinkedHashMap<>();
            String[] texts = new String[2];
            for (int s = 0; s < 2; ++s) {
                String name = program.name() + (s == 0 ? ".vsh" : ".fsh"), layer = view.where(CORE + name);
                texts[s] = layer == null ? module.vanilla(name) : view.read(CORE + name);
                origins.put(name.substring(name.indexOf('/') + 1), layer == null ? "原版" : layer.isEmpty() ? "资源包" : layer);
            }
            List<Problem> found = new ArrayList<>(Injector.inspect(adapter, program, texts, source));
            extensions(program, program.name() + ".vsh", texts[0], source, found, true);
            if (!trouble.isEmpty()) throw trouble.getFirst();
            if (compiler != null && found.stream().noneMatch(p -> p.level() == Problem.Level.ERROR)) {
                found = new ArrayList<>(found);
                found.addAll(compile(program, texts, new Injector.Pair(texts[0], texts[1], Map.of(), List.of()), source));
                compiled += program.variants().size();
            }
            report.rows.add(new Report.Row(program.name(), origins, Map.of(), found, found.stream().noneMatch(p -> p.level() == Problem.Level.ERROR)));
        }
        lightmap(view, source, report, true);
        compiled(report, compiled);
        return report;
    }

    /** Nobody but an editor changes these. Pictures and JSON are often packed anew by later steps. */
    private static boolean shader(String name) { return name.matches(".*\\.(vsh|fsh|glsl)"); }

    /** What of an injection is missing or without effect now. Pictures and JSON may have been repacked since, so they only have to exist. */
    public List<String> lost(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        Path file = root.resolve(adapter.overlay).resolve(RECORD);
        if (!Files.isRegularFile(file)) return List.of(adapter.overlay + "/" + RECORD + " 不存在");
        Json.object(Json.object(Json.parse(Files.readString(file)), RECORD).get("files"), "files").forEach((name, hash) -> {
            Path one = root.resolve(name);
            try {
                if (!Files.isRegularFile(one)) out.add(name + " 不存在");
                else if (shader(name) && !Injector.digest(Files.readAllBytes(one)).equals(hash)) out.add(name + " 被改动");
            } catch (IOException error) { out.add(name + " 无法读取"); }
        });
        try {
            Meta meta = Meta.parse(Files.readAllBytes(root.resolve(Meta.PATH)));
            List<String> active = meta.active(adapter);
            if (meta.broken() != null) out.add(Meta.PATH + " 无效，" + meta.broken());
            else if (!active.contains(adapter.overlay)) out.add(Meta.PATH + " 里没有 " + adapter.overlay + " 的 overlay 条目");
            else for (String later : active.subList(active.indexOf(adapter.overlay) + 1, active.size())) for (String program : adapter.programs.keySet()) for (String end : List.of(".vsh", ".fsh")) {
                if (Files.exists(root.resolve(later + "/" + CORE + program + end))) out.add(later + " 又覆盖了 " + program + end);
            }
        } catch (IOException | IllegalArgumentException error) { out.add(Meta.PATH + " 无法读取，" + error.getMessage()); }
        return out;
    }

    // ---- The record of an injection ----

    private record Record(Map<String, String> files, byte[] original, String written) { }

    private byte[] record(byte[] original, byte[] changed, Map<String, byte[]> files, Report report) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("injector", Injector.FORMAT);
        out.put("module", module.info);
        String text = new String(original, StandardCharsets.UTF_8);
        boolean exact = java.util.Arrays.equals(Shaderc.utf8(text), original);
        out.put(exact ? "original_mcmeta" : "original_mcmeta_base64", exact ? text : java.util.Base64.getEncoder().encodeToString(original));
        out.put("written_mcmeta", Injector.digest(changed));
        Map<String, Object> base = new TreeMap<>(), hashes = new TreeMap<>();
        report.rows.forEach(row -> base.putAll(row.origins()));
        files.forEach((name, data) -> hashes.put(name, Injector.digest(data)));
        out.put("base", base);
        out.put("files", hashes);
        return Shaderc.utf8(Json.write(out));
    }

    /** Null without an earlier injection. A folder of our name which we did not write is a conflict. */
    private Record record(Path root, Report report) throws IOException {
        Path home = root.resolve(adapter.overlay), file = home.resolve(RECORD);
        if (!Files.isDirectory(home)) return null;
        try {
            Map<String, Object> json = Json.object(Json.parse(Files.readString(file)), RECORD);
            Map<String, String> files = new TreeMap<>();
            Json.object(json.get("files"), "files").forEach((name, hash) -> files.put(name, hash.toString()));
            int repacked = 0;
            for (var entry : files.entrySet()) {
                Path one = root.resolve(entry.getKey()).normalize();
                if (!one.startsWith(home.normalize())) throw new IllegalArgumentException("记录指向 overlay 之外的 " + entry.getKey());
                if (Files.isRegularFile(one) && !Injector.digest(Files.readAllBytes(one)).equals(entry.getValue())) {
                    if (!shader(entry.getKey())) {
                        ++repacked;
                        continue;
                    }
                    report.general.add(Problem.error("modified", entry.getKey(), "接入后有人改过这个文件，继续会丢掉这些改动", "把改动移到资源包自己的文件里，删掉 " + adapter.overlay + " 后重试"));
                }
            }
            if (repacked > 0) report.general.add(Problem.note("repacked", adapter.overlay, repacked + " 个贴图或 JSON 在接入后被重新写过，通常来自资源包的压缩步骤"));
            Object encoded = json.get("original_mcmeta_base64");
            return new Record(files, encoded != null ? java.util.Base64.getDecoder().decode(encoded.toString()) : Shaderc.utf8(json.get("original_mcmeta").toString()), json.get("written_mcmeta").toString());
        } catch (IOException | IllegalArgumentException | NullPointerException error) {
            if (error instanceof IOException io && !(io instanceof java.nio.file.NoSuchFileException)) throw io;
            report.general.add(Problem.error("record", adapter.overlay, "文件夹已存在，但没有可用的接入记录  " + error.getMessage(), "确认内容后删除或改名"));
            return null;
        }
    }

    // ---- Shaders ----

    /** Files for #include as the client finds them. Our own come from the module, or from the pack itself when it is checked as it is. */
    private Preprocessor.Includes includes(View view, boolean own, List<IOException> trouble) {
        Map<String, String> includes = new TreeMap<>();
        return id -> {
            String name = id.contains(":") ? id : "minecraft:" + id;
            if (includes.containsKey(name)) return includes.get(name);
            String space = name.substring(0, name.indexOf(':')), path = name.substring(name.indexOf(':') + 1), found = null;
            if (space.matches("[a-z0-9_.-]+") && path.matches("[a-z0-9_./-]+") && !path.contains("..")) try {
                String file = "assets/" + space + "/shaders/include/" + path;
                if (space.equals("modelui") && !own) found = module.assets.containsKey(file) ? new String(module.assets.get(file), StandardCharsets.UTF_8) : null;
                else if (view != null) found = view.read(file);
                if (found == null && space.equals("minecraft")) found = module.vanilla("include/" + path);
            } catch (IOException error) { trouble.add(error); }
            includes.put(name, found);
            return found;
        };
    }

    private void compiled(Report report, int count) {
        if (compiler != null && count == 0) report.compile = "未执行，前面的检查没有通过";
        else if (compiler != null) report.compile = "ShaderC 编译了 " + count + " 个管线变体，每个按 " + Shaderc.DEVICES.size() + " 种设备宏"
            + (report.problems().stream().anyMatch(p -> p.code().startsWith("compile")) ? "，有错误" : "，全部通过");
    }

    /** Composed text by name such as core/text.vsh. Pairs with a conflict are left out and explained in the report. */
    private Map<String, String> compose(View view, Report report) throws IOException {
        Map<String, String> out = new TreeMap<>();
        List<IOException> trouble = new ArrayList<>();
        Preprocessor.Includes source = includes(view, false, trouble);
        int compiled = 0;
        for (Adapter.Program program : adapter.programs.values()) {
            Map<String, String> origins = new LinkedHashMap<>();
            String[] base = new String[2];
            List<Problem> early = new ArrayList<>();
            for (int s = 0; s < 2; ++s) {
                String name = program.name() + (s == 0 ? ".vsh" : ".fsh"), layer = view == null ? null : view.where(CORE + name);
                base[s] = layer == null ? module.vanilla(name) : view.read(CORE + name);
                if (base[s] == null) throw new IOException("模块包缺少原版的 " + name);
                origins.put(name.substring(name.indexOf('/') + 1), layer == null ? "原版" : layer.isEmpty() ? "资源包" : layer);
                String clean = Injector.strip(base[s]);
                if (clean == null) early.add(Problem.error("injected", name, "含有被改动过的 ModelUI 接入代码", "改用接入前的原始文件"));
                else base[s] = extensions(program, name, clean, source, early, false);
            }
            Injector.Pair pair = early.isEmpty() ? Injector.compose(adapter, program, base[0], base[1], source) : new Injector.Pair(null, null, Map.of(), early);
            if (!trouble.isEmpty()) throw trouble.getFirst();
            if (!pair.failed()) {
                List<Problem> scope = new ArrayList<>();
                extensions(program, program.name() + ".vsh", pair.vertex(), source, scope, true);
                if (!scope.isEmpty()) pair = new Injector.Pair(null, null, pair.bindings(), scope);
            }
            if (!pair.failed() && compiler != null) {
                List<Problem> found = compile(program, base, pair, source);
                compiled += program.variants().size();
                if (!found.isEmpty()) {
                    List<Problem> all = new ArrayList<>(pair.problems());
                    all.addAll(found);
                    pair = new Injector.Pair(null, null, pair.bindings(), all);
                }
            }
            report.rows.add(new Report.Row(program.name(), origins, pair.bindings(), pair.problems(), !pair.failed()));
            if (!pair.failed()) {
                out.put(program.name() + ".vsh", pair.vertex());
                out.put(program.name() + ".fsh", pair.fragment());
            }
        }
        if (module.lightmap != null && out.containsKey("core/item.fsh") && lightmap(view, source, report, false))
            out.put("core/lightmap.fsh", module.lightmap);
        compiled(report, compiled);
        return out;
    }

    /** Telemetry owns alpha. Only the original 26.3 stage and this exact patch are safe inputs. */
    private boolean lightmap(View view, Preprocessor.Includes source, Report report, boolean verify) throws IOException {
        if (module.lightmap == null) return true;
        String name = "core/lightmap.fsh";
        String base = module.vanilla(name);
        String actual = view == null ? null : view.read(CORE + name);
        String patch = module.lightmap;
        String marker = "    fragColor = vec4(color, 1.0);";
        String replacement = "    fragColor = vec4(color, labLightmapByte());";
        String entry = "void main() {\n    // Calculate block";
        if (base != null) base = base.replace("\r\n", "\n");
        if (actual != null) actual = actual.replace("\r\n", "\n");
        int start = patch.indexOf("\nfloat labLightmapValue(int index) {"), end = patch.indexOf(entry);
        if (base == null || start < 0 || end <= start || !patch.contains(replacement)
            || !base.equals((patch.substring(0, start) + patch.substring(end)).replace(replacement, marker))
            || !patch.equals(actual) && (verify || actual != null && !base.equals(actual))) {
            report.general.add(Problem.error("lightmap", name, "光图与原版或旁路补丁不匹配，拒绝覆盖", "关闭 lightmap telemetry 后重新构建"));
            return false;
        }
        if (compiler != null) for (var device : Shaderc.DEVICES) {
            String error = compiler.compile(name, patch, false, device, source);
            if (!error.isEmpty()) {
                report.general.add(Problem.error("compile-lightmap", name, error, "检查光图和 include"));
                return false;
            }
        }
        return true;
    }

    private String extensions(Adapter.Program program, String name, String text, Preprocessor.Includes includes,
                              List<Problem> problems, boolean verify) {
        Object all = module.info.get("extensions");
        if (all == null) return text;
        if (!(all instanceof Map<?, ?> byFile)) {
            problems.add(Problem.error("module", Module.INFO, "extensions 应为文件名到扩展数组的对象", "重新生成模块包"));
            return text;
        }
        Object wanted = byFile.get(name);
        if (wanted == null) return text;
        if (!(wanted instanceof List<?> names)) {
            problems.add(Problem.error("module", Module.INFO, "extensions." + name + " 应为数组", "重新生成模块包"));
            return text;
        }
        List<Map<String, String>> scopes = new ArrayList<>();
        for (var variant : program.variants()) for (var device : Shaderc.DEVICES) {
            Map<String, String> macros = new LinkedHashMap<>(variant.defines());
            macros.putAll(device);
            var p = Preprocessor.run(text, name, macros, includes);
            if (!verify) scopes.add(p.extensions);
            else if (p.rasterScope != null) scopes.add(p.rasterScope);
        }
        StringBuilder add = new StringBuilder();
        for (Object value : new java.util.LinkedHashSet<>(names)) {
            if (!(value instanceof String ext) || !ext.matches("GL_KHR_shader_subgroup_(basic|ballot)")) {
                problems.add(Problem.error("module", Module.INFO, "不支持的扩展 " + value, "重新生成模块包"));
                continue;
            }
            boolean missing = false, disabled = false;
            for (var scope : scopes) {
                String mode = scope.getOrDefault(ext, scope.get("all"));
                disabled |= "disable".equals(mode);
                missing |= mode == null;
            }
            if (disabled || verify && missing) problems.add(Problem.error("extension", name, "目标着色器显式禁用或未启用 " + ext,
                "检查 #extension 和有效条件分支"));
            else if (missing) add.append("#extension ").append(ext).append(" : enable\n");
        }
        if (add.isEmpty()) return text;
        int lineEnd = text.indexOf('\n');
        if (lineEnd < 0 || !text.substring(0, lineEnd).stripLeading().startsWith("#version")) {
            problems.add(Problem.error("extension", name, "着色器没有首行 #version，无法安全放置扩展", "保留该版原版的 #version 行"));
            return text;
        }
        return text.substring(0, lineEnd + 1) + add + text.substring(lineEnd + 1);
    }

    private List<Problem> compile(Adapter.Program program, String[] base, Injector.Pair pair, Preprocessor.Includes includes) throws IOException {
        for (Adapter.Variant variant : program.variants()) for (Map<String, String> device : Shaderc.DEVICES) for (int s = 0; s < 2; ++s) {
            Map<String, String> defines = new LinkedHashMap<>(variant.defines());
            defines.putAll(device);
            String name = program.name() + (s == 0 ? ".vsh" : ".fsh");
            String message = compiler.compile(name, s == 0 ? pair.vertex() : pair.fragment(), s == 0, defines, includes);
            if (message.isEmpty()) continue;
            String own = compiler.compile(name, base[s], s == 0, defines, includes);
            boolean theirs = !own.isEmpty();
            String text = (theirs ? own : message).lines().limit(6).reduce((a, b) -> a + "\n        " + b).orElse("");
            return List.of(Problem.error(theirs ? "compile-base" : "compile", name + " (" + variant.name() + ")",
                (theirs ? "基础着色器自己就无法编译\n        " : "接入后无法编译\n        ") + text,
                theirs ? "先修好这个文件" : "按错误说明改名或按手动接入说明处理"));
        }
        return List.of();
    }
}
