package lab.modelui.composer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lab.modelui.composer.Adapter.Need;
import lab.modelui.composer.Adapter.Program;
import lab.modelui.composer.Adapter.Range;
import lab.modelui.composer.Adapter.Share;
import lab.modelui.composer.Unit.Kind;
import lab.modelui.composer.Unit.Symbol;

/**
 * Puts the renderer into one pair of shaders without touching a statement of them. In the variants which can carry a
 * model the preprocessor renames their main, and a new main behind them decides per vertex and pixel who draws.
 * All other variants stay the same token for token, which compose() proves before it returns anything.
 */
final class Injector {
    /** Both texts and the bindings which differ from the defaults. Texts are null after an error. */
    record Pair(String vertex, String fragment, Map<String, String> bindings, List<Problem> problems) {
        boolean failed() { return problems.stream().anyMatch(p -> p.level() == Problem.Level.ERROR); }
    }

    static final int FORMAT = 1;
    private static final String OPEN = "// >>> ModelUI ", CLOSE = "// <<< ModelUI";
    private static final Pattern BLOCK = Pattern.compile("(\\n?)// >>> ModelUI (\\d+) (prologue|epilogue)([^\\n]*)\\n(?:(?!// >>> ModelUI )[^\\n]*\\n)*?// <<< ModelUI\\n");
    private static final Pattern INCLUDE = Pattern.compile("#[ \\t]*include[ \\t]*[<\"]([^>\"]+)[>\"]");
    private static final Set<String> BUILTINS = Set.of(("radians degrees sin cos tan asin acos atan pow exp log exp2 log2 sqrt inversesqrt abs sign floor trunc round "
        + "ceil fract mod modf min max clamp mix step smoothstep isnan isinf floatBitsToInt floatBitsToUint intBitsToFloat uintBitsToFloat length distance dot cross "
        + "normalize reflect refract transpose determinant inverse lessThan lessThanEqual greaterThan greaterThanEqual equal notEqual any all not textureSize texture "
        + "texelFetch textureLod dFdx dFdy fwidth").split(" "));

    private final Adapter adapter;
    private final Program program;
    private final Adapter.Override override;
    private final Preprocessor.Includes includes;
    private final Set<Problem> problems = new LinkedHashSet<>();

    private Injector(Adapter adapter, Program program, Preprocessor.Includes includes) {
        this.adapter = adapter;
        this.program = program;
        this.override = adapter.override(program.name());
        this.includes = includes;
    }

    static Pair compose(Adapter adapter, Program program, String vertex, String fragment, Preprocessor.Includes includes) {
        Injector injector = new Injector(adapter, program, includes);
        Map<String, String> bindings = new TreeMap<>();
        String[] texts = injector.run(vertex, fragment, bindings);
        return new Pair(texts == null ? null : texts[0], texts == null ? null : texts[1], bindings, merged(injector.problems));
    }

    /** One entry for a finding which several variants share. */
    private static List<Problem> merged(Set<Problem> problems) {
        Map<Problem, List<String>> groups = new LinkedHashMap<>();
        for (Problem p : problems) {
            Matcher m = Pattern.compile("(.*) \\(([^()]+)\\)").matcher(p.where());
            boolean variant = m.matches();
            groups.computeIfAbsent(new Problem(p.level(), p.code(), variant ? m.group(1) : p.where(), p.message(), p.hint()), k -> new ArrayList<>()).addAll(variant ? List.of(m.group(2)) : List.of());
        }
        return groups.entrySet().stream().map(e -> {
            List<String> names = e.getValue();
            String where = e.getKey().where() + (names.isEmpty() ? "" : names.size() == 1 ? " (" + names.getFirst() + ")" : " (" + names.getFirst() + " 等 " + names.size() + " 个变体)");
            return new Problem(e.getKey().level(), e.getKey().code(), where, e.getKey().message(), e.getKey().hint());
        }).toList();
    }

    // ---- Removing an earlier injection ----

    /** The text before an injection. Returns it unchanged when there was none, null when somebody edited the injected parts. */
    static String strip(String source) {
        if (!source.contains(OPEN)) return source;
        String digest = null;
        boolean ended = false;
        StringBuilder out = new StringBuilder();
        Matcher m = BLOCK.matcher(source);
        int at = 0;
        while (m.find()) {
            out.append(source, at, m.start());
            boolean epilogue = m.group(3).equals("epilogue");
            if (!epilogue) out.append(m.group(1));      // the line end before the prologue belongs to #version
            else {
                Matcher tail = Pattern.compile(" base=([0-9a-f]{16})( ended)?").matcher(m.group(4));
                if (!tail.matches()) return null;
                digest = tail.group(1);
                ended = tail.group(2) != null;
                if (ended) out.append(m.group(1));
            }
            at = m.end();
        }
        out.append(source, at, source.length());
        String base = out.toString();
        return digest != null && !base.contains(OPEN) && !base.contains(CLOSE) && digest(base).equals(digest) ? base : null;
    }

    static String digest(String text) { return digest(text.getBytes(StandardCharsets.UTF_8)).substring(0, 16); }
    static String digest(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    // ---- Composition ----

    /** One stage of the carrying shader in one variant. */
    private record Scan(Preprocessor text, Unit unit) { }

    private Scan scan(String source, String file, Map<String, String> defines) {
        Preprocessor p = Preprocessor.run(source, file, defines, includes);
        return new Scan(p, Unit.parse(p.output));
    }

    private boolean carries(Map<String, String> defines) {
        return Preprocessor.run("#if " + program.carrier() + "\n1\n#endif", "carrier", defines, includes).output.size() == 1;
    }

    private void error(String code, String where, String message, String hint) {
        if (override.accept().contains(code)) problems.add(Problem.warning(code, where, message + "（专用适配器已接受）", ""));
        else problems.add(Problem.error(code, where, message, hint));
    }

    private boolean failed() { return problems.stream().anyMatch(p -> p.level() == Problem.Level.ERROR); }

    private String[] run(String vertex, String fragment, Map<String, String> bindings) {
        String[] base = {vertex, fragment}, files = {program.name() + ".vsh", program.name() + ".fsh"};
        for (int s = 0; s < 2; ++s) shape(base[s], files[s]);
        if (failed()) return null;

        Map<Adapter.Variant, Scan[]> before = new LinkedHashMap<>();
        List<Scan[]> carriers = new ArrayList<>();
        for (Adapter.Variant variant : program.variants()) {
            Scan[] pair = {scan(vertex, files[0], variant.defines()), scan(fragment, files[1], variant.defines())};
            before.put(variant, pair);
            boolean carrier = carries(variant.defines());
            if (carrier) carriers.add(pair);
            for (int s = 0; s < 2; ++s) base(pair[s], files[s], variant.name(), carrier);
        }
        if (failed()) return null;

        List<Map<String, String>> defines = List.of(new LinkedHashMap<>(), new LinkedHashMap<>());
        List<Set<String>> undefine = List.of(new TreeSet<>(), new TreeSet<>());
        List<List<String>> declare = List.of(new ArrayList<>(), new ArrayList<>());
        for (int s = 0; s < 2; ++s) bind(carriers, s, files[s], defines.get(s), undefine.get(s), declare.get(s));
        locate(carriers, defines);
        if (failed()) return null;

        String[] texts = new String[2];
        for (int s = 0; s < 2; ++s) {
            texts[s] = write(base[s], program.stage(s == 0).entry(), defines.get(s), undefine.get(s), declare.get(s));
            defines.get(s).forEach(bindings::put);
        }
        verify(before, texts, files);
        return failed() ? null : texts;
    }

    /** Textual conditions which hold for all variants. */
    private void shape(String source, String file) {
        List<Token> tokens = Token.read(source, file, Token.continues(source));
        Matcher version = Token.version(source);
        if (!version.find()) error("version", file, "没有 #version", "26.3 的核心着色器以 #version 330 开头，请使用该版本的着色器");
        else if (version.find()) error("version", file, "有多个 #version", "只保留第一行的 #version");
        if (source.contains(OPEN) || source.contains(CLOSE) || source.contains("<modelui:") || source.contains("labBaseMain")) {
            error("injected", file, "已经含有 ModelUI 的接入代码，但不是完整的当前格式", "改用接入前的原始文件");
        }
        for (int i = 1; i + 1 < tokens.size(); ++i) {
            if (tokens.get(i - 1).is("#") && (tokens.get(i).is("define") || tokens.get(i).is("undef")) && tokens.get(i + 1).is("main")) {
                error("main-macro", tokens.get(i).at(), "已有宏把 main 改名，别的合成工具可能处理过这个文件", "先对原始着色器接入 ModelUI，再运行另一个工具，或按手动接入说明处理");
            }
        }
    }

    /** The carrying shader on its own, before anything is added. */
    private void base(Scan scan, String file, String variant, boolean carrier) {
        Preprocessor text = scan.text();
        String where = file + " (" + variant + ")";
        for (String failure : text.failures) {
            boolean old = failure.endsWith("#moj_import");
            error("base", where, "基础着色器本身有问题  " + failure, old ? "#moj_import 是旧版本写法，26.3 使用 #include" : "先修好这个文件，或换成适用于 26.3 的版本");
        }
        if (!carrier) return;
        for (String failure : scan.unit().failures) error("parse", where, "无法解析  " + failure, "按手动接入说明处理，并把文件发给维护者");
        if (text.version != 330 && text.version < 400 || text.profile.equals("es")) error("version", where, "#version " + text.version + " " + text.profile + " 不受支持", "改为 #version 330");
        List<Symbol> mains = scan.unit().of(Kind.FUNCTION).stream().filter(f -> f.name().equals("main")).toList();
        if (mains.size() != 1) error("main", where, "应有一个 void main()，实际有 " + mains.size() + " 个", "合并或补全 main");
        else if (!mains.getFirst().type().equals("void") || !mains.getFirst().signature().isEmpty()) error("main", where, "main 的签名不是 void main()", "改为 void main()");
    }

    /** Attributes, uniforms, outputs, leaked macros and include guards of one stage. */
    private void bind(List<Scan[]> carriers, int s, String file, Map<String, String> defines, Set<String> undefine, List<String> declare) {
        Adapter.Stage stage = program.stage(s == 0);
        Map<String, String> given = override.stage(s == 0);
        defines.putAll(given);
        Reach reach = reach(stage.entry());
        Set<String> words = reach.all();

        for (Scan[] pair : carriers) {
            Scan scan = pair[s];
            scan.text().touched.forEach((name, file2) -> {
                if (!scan.text().macros.containsKey(name) || !words.contains(name) || reach.guards.contains(name) || name.equals("LAB_CARRIER")) return;
                // One from a file which the entry reads as well belongs to that file. It may only go when nobody but us still sees it.
                boolean theirs = reach.files.containsKey(file2) && !(reach.ours().contains(name)
                    && reach.files.entrySet().stream().allMatch(e -> e.getKey().startsWith("modelui:") || !e.getValue().contains(name) || scan.text().included.contains(e.getKey())));
                if (!theirs) undefine.add(name);
            });
            for (Symbol f : scan.unit().symbols) {
                if (BUILTINS.contains(f.name()) && words.contains(f.name()) && f.global()) {
                    boolean function = f.kind() == Kind.FUNCTION || f.kind() == Kind.PROTOTYPE;
                    error("builtin", f.at().at(), "用内建函数 " + f.name() + " 的名字声明了" + (function ? "函数 (" + f.signature() + ")" : "变量") + "，渲染核心也会受影响",
                        "改名" + (function ? "，或确认行为一致后在专用适配器里 accept builtin" : ""));
                }
            }
            if (scan.unit().layouts.contains("early_fragment_tests") && !program.name().equals("core/text")) {
                error("depth", file, "声明了 early_fragment_tests，逐像素深度会失效", "去掉这个声明");
            }
            Symbol depth = scan.unit().find("gl_FragDepth");
            if (depth != null && !program.name().equals("core/text")) error("depth", depth.at().at(), "重新声明了 gl_FragDepth，深度可能只允许单向修改", "去掉这个声明");
        }

        // Packs append to vanilla includes behind the guard. Such a file must not come in twice.
        for (String id : direct(stage.entry())) {
            if (!id.startsWith("modelui:") && carriers.stream().allMatch(pair -> pair[s].text().included.contains(id)) && !repeatable(id)) defines.put(has(id), "");
        }
        for (Need need : stage.attributes()) direct(carriers, s, need, Kind.INPUT, given, defines, declare);
        for (Need need : stage.outputs()) direct(carriers, s, need, Kind.OUTPUT, given, defines, declare);
        for (Need need : stage.inputs()) {
            if (given.containsKey(need.bind())) continue;
            for (Scan[] pair : carriers) {
                Symbol found = pair[s].unit().find(need.name());
                if (found == null || found.kind() != Kind.INPUT || !found.global() || found.array() > 0 || !found.type().equals(need.type())) {
                    error("interface", file, "渲染需要的插值 " + need.type() + " " + need.name() + (found == null ? " 不存在" : " 变为 " + shown(found)),
                        "在专用适配器里用 " + need.bind() + " 指定同义的表达式");
                }
            }
        }
        for (Need need : stage.members()) {
            for (Scan[] pair : carriers) {
                Unit unit = pair[s].unit();
                Symbol found = unit.symbols.stream().filter(v -> v.name().equals(need.name()) && (v.kind() == Kind.MEMBER || v.kind() == Kind.UNIFORM)).findFirst().orElse(null);
                boolean included = pair[s].text().included.contains(need.source());
                if (found != null) {
                    // Declared by hand. The include would declare it again.
                    if (!included) defines.put(has(need.source()), "");
                    if (!found.global() && !given.containsKey(need.bind())) {
                        if (need.bind().isEmpty()) error("uniform", found.at().at(), need.name() + " 位于带实例名的块里", "去掉块的实例名");
                        else same(defines, need.bind(), found.path(), file);
                    }
                    if (!found.type().equals(need.type())) error("uniform", found.at().at(), need.name() + " 的类型为 " + found.type() + "，应为 " + need.type(), "恢复原版的 uniform 块");
                } else if (included && !given.containsKey(need.bind())) {
                    error("uniform", file, "改过的 " + need.source() + " 不再提供 " + need.name(), "在专用适配器里用 " + (need.bind().isEmpty() ? "同名声明" : need.bind()) + " 指定来源");
                }
            }
        }
        // These are used inside functions with local variables of their own. All others are copied to a global first.
        for (String bind : List.of("LAB_ATLAS", "LAB_COORD", "LAB_SHARE", "LAB_SHARED")) {
            for (Token t : Token.read(defines.getOrDefault(bind, ""), file)) {
                if (t.word() && reach.inner().contains(t.text()) && carriers.stream().anyMatch(pair -> pair[s].unit().find(t.text()) != null)) {
                    error("binding", file, bind + " 指向的 " + t.text() + " 与渲染核心的局部变量同名", "在基础着色器里给它改名");
                }
            }
        }
        if (!given.containsKey(adapter.atlas.bind())) {
            for (Scan[] pair : carriers) {
                Symbol found = pair[s].unit().find(adapter.atlas.name());
                if (found == null) continue;
                if (found.kind() != Kind.UNIFORM || !found.type().equals(adapter.atlas.type())) error("sampler", found.at().at(), adapter.atlas.name() + " 不是 sampler2D", "改回原版的采样器");
                defines.put("LAB_ATLAS_DECLARED", "");
            }
            if (defines.containsKey("LAB_ATLAS_DECLARED") && carriers.stream().anyMatch(pair -> pair[s].unit().find(adapter.atlas.name()) == null)) {
                error("sampler", file, adapter.atlas.name() + " 只在一部分变体里声明", "在所有变体里声明它");
            }
        }
    }

    /** An attribute or colour output is known by its location. It may have another name or be missing altogether. */
    private void direct(List<Scan[]> carriers, int s, Need need, Kind kind, Map<String, String> given, Map<String, String> defines, List<String> declare) {
        if (given.containsKey(need.bind())) return;
        String file = program.name() + (s == 0 ? ".vsh" : ".fsh");
        Set<String> names = new TreeSet<>();
        for (Scan[] pair : carriers) {
            Symbol found = pair[s].unit().located(kind, need.location());
            if (found == null) { names.add(""); continue; }
            names.add(found.name());
            if (!found.type().equals(need.type()) || found.array() > 0) {
                error("interface", found.at().at(), "location " + need.location() + " 声明为 " + shown(found) + "，应为 " + need.type() + " 类型的单个变量", "恢复原版的声明，或在专用适配器里指定 " + need.bind());
            }
        }
        if (names.size() > 1) error("interface", file, "location " + need.location() + " 在不同变体里的声明不一致 " + names, "统一声明");
        String name = names.iterator().next();
        if (name.isEmpty()) {
            name = "labBase" + need.name();     // the entry files have labColor and others for themselves
            declare.add("layout(location=" + need.location() + ") " + (kind == Kind.INPUT ? "in " : "out ") + need.type() + " " + name + ";");
        }
        if (!name.equals(need.name())) defines.put(need.bind(), name);
    }

    private static String shown(Symbol v) { return v.type() + " " + v.path() + (v.array() > 0 ? "[" + v.array() + "]" : ""); }

    private void same(Map<String, String> defines, String bind, String value, String file) {
        String old = defines.put(bind, value);
        if (old != null && !old.equals(value)) error("interface", file, bind + " 在不同变体里对应 " + old + " 和 " + value, "统一声明");
    }

    /** Free locations for our own varyings, and vanilla varyings which only ordinary draws need. */
    private void locate(List<Scan[]> carriers, List<Map<String, String>> defines) {
        Map<Integer, String> taken = new TreeMap<>();
        for (Scan[] pair : carriers) for (int s = 0; s < 2; ++s) for (Symbol v : pair[s].unit().of(s == 0 ? Kind.OUTPUT : Kind.INPUT)) {
            if (v.name().startsWith("gl_")) continue;
            if (v.location() < 0) {
                error("interface", v.at().at(), "插值 " + v.name() + " 没有 layout(location)", "26.3 按 location 连接两个阶段，请补上");
                continue;
            }
            for (int i = 0; i < v.slots(); ++i) taken.putIfAbsent(v.location() + i, v.name());
        }
        if (failed()) return;
        List<Range> ranges = new ArrayList<>(program.own());
        for (Share share : program.share()) {
            if (share.values().stream().anyMatch(v -> override.vertex().containsKey(v.bind()) || v.bind().isEmpty() && override.vertex().keySet().stream().anyMatch(k -> k.startsWith("LAB_SHARE")))) continue;
            if (!override.locations().containsKey(share.otherwise().bind())
                    && carriers.stream().allMatch(pair -> share.values().stream().allMatch(v -> shared(pair, v)))) continue;
            ranges.add(share.otherwise());
            problems.add(Problem.note("varying", program.name(), "原版插值 " + String.join("、", share.values().stream().map(Need::name).toList()) + " 不可复用，改用独立插值"));
        }
        for (Range range : ranges) {
            Integer wish = override.locations().get(range.bind());
            int at = wish != null ? wish : range.preferred();
            if (at < 0 || !free(taken, at, range.slots())) {
                if (wish != null) { error("varying", program.name(), "专用适配器指定的 " + range.bind() + "=" + wish + " 已被占用 " + taken, "换一个空闲的位置"); continue; }
                at = 0;
                while (at + range.slots() <= adapter.locations && !free(taken, at, range.slots())) ++at;
            }
            if (!free(taken, at, range.slots())) {
                error("varying", program.name(), "插值通道不足，需要连续 " + range.slots() + " 个，上限 " + adapter.locations + "，已占用 " + taken, "减少该着色器的插值，或把几个标量合并成 vec4");
                return;
            }
            for (int i = 0; i < range.slots(); ++i) taken.put(at + i, range.bind());
            if (at != range.preferred()) for (int s = 0; s < 2; ++s) defines.get(s).put(range.bind(), Integer.toString(at));
        }
    }

    private boolean free(Map<Integer, String> taken, int at, int slots) {
        for (int i = 0; i < slots; ++i) if (taken.containsKey(at + i)) return false;
        return at + slots <= adapter.locations;
    }

    private static boolean shared(Scan[] pair, Need value) {
        Symbol out = pair[0].unit().find(value.name()), in = pair[1].unit().find(value.name());
        return out != null && in != null && out.kind() == Kind.OUTPUT && in.kind() == Kind.INPUT && out.global() && in.global() && out.type().equals(value.type()) && in.type().equals(value.type())
            && out.location() == in.location() && out.array() == 0 && in.array() == 0 && out.smooth() && in.smooth();
    }

    private String write(String base, String entry, Map<String, String> defines, Set<String> undefine, List<String> declare) {
        Matcher version = Token.version(base);
        version.find();
        String head = base.substring(0, version.end());
        boolean broken = version.group(2).isEmpty();
        boolean ended = !broken && (base.endsWith("\n") || base.endsWith("\r")) && !base.replaceAll("[\\r\\n]+$", "").endsWith("\\");
        StringBuilder out = new StringBuilder(head).append(broken ? "\n" : "");
        out.append(OPEN).append(FORMAT).append(" prologue\n#if ").append(program.carrier()).append("\n#define LAB_CARRIER\n#define main labBaseMain\n#endif\n").append(CLOSE).append('\n');
        out.append(base, version.end(), base.length()).append(ended ? "" : "\n");
        out.append(OPEN).append(FORMAT).append(" epilogue base=").append(digest(base)).append(ended ? " ended" : "").append("\n#ifdef LAB_CARRIER\n#undef main\n");
        for (String name : undefine) out.append("#undef ").append(name).append('\n');
        defines.forEach((name, value) -> out.append("#define ").append(name).append(value.isEmpty() ? "" : " " + value).append('\n'));
        for (String line : declare) out.append(line).append('\n');
        return out.append("#include <").append(entry).append(">\n#endif\n").append(CLOSE).append('\n').toString();
    }

    // ---- Proof ----

    private void verify(Map<Adapter.Variant, Scan[]> before, String[] texts, String[] files) {
        before.forEach((variant, pair) -> {
            Scan[] after = new Scan[2];
            boolean carrier = carries(variant.defines());
            for (int s = 0; s < 2; ++s) {
                String where = files[s] + " (" + variant.name() + ")";
                after[s] = scan(texts[s], files[s], variant.defines());
                List<String> was = pair[s].text().output.stream().map(Token::text).toList(), is = after[s].text().output.stream().map(Token::text).toList();
                if (!carrier) {
                    if (!was.equals(is)) error("self-check", where, "接入改变了不承载模型的变体", "这是合成器的缺陷，请报告");
                    continue;
                }
                List<String> renamed = was.stream().map(t -> t.equals("main") ? "labBaseMain" : t).toList();
                if (is.size() <= was.size() || !is.subList(0, was.size()).equals(renamed)) error("self-check", where, "接入改变了基础着色器的内容", "这是合成器的缺陷，请报告");
                for (String failure : after[s].text().failures) error("include", where, "接入后  " + failure, "检查模型包与合成器的版本是否配套");
                for (String failure : after[s].unit().failures) error("self-check", where, "接入后无法解析  " + failure, "这是合成器的缺陷，请报告");
                collisions(after[s].unit(), where);
                needs(after[s].unit(), s, where);
                names(after[s], s, where);
            }
            if (!carrier || failed()) return;
            pairing(after, variant.name());
        });
    }

    private void pairing(Scan[] stages, String variant) {
        for (Symbol in : stages[1].unit().of(Kind.INPUT)) {
            Symbol out = stages[0].unit().located(Kind.OUTPUT, in.location());
            if (in.name().startsWith("gl_") || out != null && out.type().equals(in.type()) && out.array() == in.array()) continue;
            problems.add(Problem.warning("interface", in.at().at() + " (" + variant + ")", "片元输入 " + in.type() + " " + in.name() + " 在顶点阶段"
                + (out == null ? "没有对应的输出" : "对应 " + out.type() + " " + out.name()), "如果顶点与片元着色器来自不同的资源包，请补齐缺少的那一个"));
        }
    }

    /** Looks at finished shaders, however they came about, and changes nothing. */
    static List<Problem> inspect(Adapter adapter, Adapter.Program program, String[] texts, Preprocessor.Includes includes) {
        Injector injector = new Injector(adapter, program, includes);
        for (Adapter.Variant variant : program.variants()) {
            Scan[] stages = new Scan[2];
            boolean carrier = injector.carries(variant.defines()), entered = true;
            for (int s = 0; s < 2; ++s) {
                String file = program.name() + (s == 0 ? ".vsh" : ".fsh"), where = file + " (" + variant.name() + ")", entry = program.stage(s == 0).entry();
                stages[s] = injector.scan(texts[s], file, variant.defines());
                for (String failure : stages[s].text().failures) injector.error("base", where, failure, "先修好这个文件");
                for (String failure : stages[s].unit().failures) injector.error("parse", where, "无法解析  " + failure, "检查这一处的语法");
                if (stages[s].unit().of(Kind.FUNCTION).stream().filter(f -> f.name().equals("main")).count() != 1) injector.error("main", where, "应有一个 main", "检查首尾两段接入代码是否都在");
                boolean here = stages[s].text().output.stream().anyMatch(t -> t.file().equals(entry));
                entered &= here;
                if (!carrier) {
                    if (here) injector.error("carrier", where, "这个变体不承载模型，却包含了入口文件", "接入代码要放在 " + program.carrier() + " 的条件里");
                    continue;
                }
                injector.collisions(stages[s].unit(), where);
                if (here) injector.needs(stages[s].unit(), s, where);
            }
            if (!carrier) continue;
            if (!entered) injector.error("carrier", program.name() + " (" + variant.name() + ")", "没有接入 ModelUI，模型不会显示", "两个阶段都要在末尾 #include 入口文件");
            if (!injector.failed()) injector.pairing(stages, variant.name());
        }
        return merged(injector.problems);
    }

    private void collisions(Unit unit, String where) {
        Map<String, Symbol> seen = new LinkedHashMap<>(), blocks = new LinkedHashMap<>();
        for (Symbol v : unit.symbols) {
            if (v.kind() == Kind.BLOCK) {
                Symbol old = blocks.putIfAbsent(v.name(), v);
                if (old != null) error("symbol", where, "重复声明 uniform 块 " + v.name() + "，见 " + old.at().at() + " 和 " + v.at().at(), "只保留一处，成员应与原版的 include 相同");
            }
            if (v.kind() == Kind.PROTOTYPE || v.kind() == Kind.BLOCK || !v.global()) continue;
            boolean ours = v.at().file().startsWith("modelui:");
            Symbol old = seen.putIfAbsent(v.name(), v);
            if (old == null) continue;
            boolean both = v.kind() == Kind.FUNCTION && old.kind() == Kind.FUNCTION, foreign = ours != old.at().file().startsWith("modelui:");
            if (both && !foreign && !v.signature().equals(old.signature())) continue;
            error("symbol", where, "重复声明 " + v.name() + "，见 " + old.at().at() + " 和 " + v.at().at(), foreign ? "在基础着色器里给它改名" : "去掉重复的声明或 include");
        }
    }

    /** Foreign names which would mean something else inside the functions of the renderer. */
    private void names(Scan scan, int s, String where) {
        Reach reach = reach(program.stage(s == 0).entry());
        Set<String> ours = reach.ours();
        scan.text().touched.forEach((name, file) -> {
            if (scan.text().macros.containsKey(name) && ours.contains(name) && !file.startsWith("modelui:") && !name.startsWith("LAB_") && !reach.guards.contains(name)) {
                error("macro", where, file + " 的宏 " + name + " 与渲染核心里的名字相同", "给这个宏改名");
            }
        });
        for (Symbol v : scan.unit().of(Kind.STRUCT)) {
            if (reach.listed.contains(v.name()) && !v.at().file().startsWith("modelui:")) error("symbol", v.at().at(), "结构体 " + v.name() + " 与渲染核心里的变量同名", "给这个结构体改名");
        }
    }

    private void needs(Unit unit, int s, String where) {
        Adapter.Stage stage = program.stage(s == 0);
        Map<String, String> given = override.stage(s == 0);
        for (Need need : stage.members()) {
            if (!given.containsKey(need.bind()) && unit.symbols.stream().noneMatch(v -> v.name().equals(need.name()) && v.type().equals(need.type()))) {
                error("uniform", where, "缺少 " + need.type() + " " + need.name(), "补上 #include <" + need.source() + ">");
            }
        }
        for (Need need : stage.functions()) {
            boolean found = unit.of(Kind.FUNCTION).stream().anyMatch(f -> f.name().equals(need.name()) && f.signature().equals(need.source()) && f.type().equals(need.type()));
            if (!found) error("function", where, "找不到 " + need.type() + " " + need.name() + "(" + need.source() + ")", "资源包改过原版的 include，请补一个同签名的函数");
        }
    }

    // ---- What the renderer mentions ----

    /** The macro which keeps an entry file from including something, see pack/shaders/entry_*.glsl. */
    private static String has(String id) { return "LAB_HAS_" + id.substring(id.indexOf(':') + 1).replace(".glsl", "").toUpperCase(java.util.Locale.ROOT); }

    private boolean repeatable(String id) {
        String one = "#include <" + id + ">\n";
        return Preprocessor.run(one, id, Map.of(), includes).output.size() == Preprocessor.run(one + one, id, Map.of(), includes).output.size();
    }

    private List<String> direct(String id) {
        List<String> out = new ArrayList<>();
        String source = includes.get(id);
        if (source == null) return out;
        Matcher m = INCLUDE.matcher(source);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    /** The files which an entry pulls in with the names in them. A macro of the carrying shader with one of them would change their meaning. */
    private record Reach(String entry, Map<String, Set<String>> files, Set<String> guards, Set<String> listed) {
        private Set<String> names(java.util.function.Predicate<String> file) {
            Set<String> out = new HashSet<>();
            files.forEach((id, words) -> { if (file.test(id)) out.addAll(words); });
            return out;
        }
        Set<String> all() { return names(id -> true); }
        Set<String> ours() { return names(id -> id.startsWith("modelui:")); }
        /** Names of the renderer proper. Only the entry file knows those of the game. */
        Set<String> inner() { return names(id -> id.startsWith("modelui:") && !id.equals(entry)); }
    }

    private final Map<String, Reach> reached = new java.util.HashMap<>();

    private Reach reach(String entry) {
        return reached.computeIfAbsent(entry, id -> {
            Reach out = new Reach(id, new LinkedHashMap<>(), new HashSet<>(), new HashSet<>());
            walk(id, out);
            return out;
        });
    }

    /** The second and later names of declarations such as "vec3 a,b". Only there a type of the same name is a syntax error. */
    private static void listed(List<Token> tokens, Set<String> out) {
        for (int i = 0; i + 2 < tokens.size(); ++i) {
            if (!Unit.basic(tokens.get(i).text()) || !tokens.get(i + 1).word() || tokens.get(i + 2).is("(")) continue;
            int depth = 0;
            for (int k = i + 2; k + 2 < tokens.size() && depth >= 0 && !tokens.get(k).is(";"); ++k) {
                Token t = tokens.get(k);
                if (t.is("(") || t.is("[") || t.is("{")) ++depth;
                if (t.is(")") || t.is("]") || t.is("}")) --depth;
                if (depth == 0 && t.is(",") && tokens.get(k + 1).word() && !tokens.get(k + 2).word()) out.add(tokens.get(k + 1).text());
            }
        }
    }

    private void walk(String id, Reach out) {
        if (!id.contains(":")) id = "minecraft:" + id;
        String source = includes.get(id);
        if (source == null || out.files.containsKey(id)) return;
        Set<String> words = new HashSet<>();
        List<Token> tokens = Token.read(source, id).stream().filter(t -> t.kind() != Token.Kind.END).toList();
        for (Token t : tokens) if (t.word()) words.add(t.text());
        out.files.put(id, words);
        if (id.startsWith("modelui:")) listed(tokens, out.listed);
        String guard = guard(id);
        if (guard != null) out.guards.add(guard);
        for (String next : direct(id)) walk(next, out);
    }

    /** Name in the #ifndef which opens an include file, null without one. */
    private String guard(String id) {
        String source = includes.get(id);
        if (source == null) return null;
        List<Token> t = Token.read(source, id).stream().filter(v -> v.kind() != Token.Kind.END).limit(6).toList();
        boolean fits = t.size() == 6 && t.get(0).is("#") && t.get(1).is("ifndef") && t.get(3).is("#") && t.get(4).is("define") && t.get(5).text().equals(t.get(2).text());
        return fits ? t.get(2).text() : null;
    }
}
