package lab.modelui.composer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Runs without a client. The shaders below have the interface of 26.3 and nothing else. */
public final class ComposerTest {
    private static int checks;

    private static void check(boolean ok, Object what) {
        ++checks;
        if (!ok) throw new AssertionError(what);
    }

    private static void same(Object want, Object have) { check(want.equals(have), "\n  want " + want + "\n  have " + have); }

    private static String tokens(String source, Map<String, String> defines, Map<String, String> files) {
        Preprocessor p = Preprocessor.run(source, "t", defines, files::get);
        return (p.failures.isEmpty() ? "" : "! ") + p.output.stream().map(Token::text).collect(Collectors.joining(" "));
    }

    private static String tokens(String source) { return tokens(source, Map.of(), Map.of()); }

    public static void main(String[] args) throws Exception {
        preprocessor();
        declarations();
        json();
        metadata();
        injection();
        rollback();
        fuzz();
        System.out.println("Composer: " + checks + " checks passed");
    }

    private static void preprocessor() {
        same("a c", tokens("a // b\nc"));
        same("a d", tokens("a /* b\n c */ d"));
        same("a b c", tokens("a // x \\\nb c"));                                   // no continued comments before 4.20
        same("c", tokens("#version 420\n// x \\\nb\nc").replace("a ", ""));
        same("1 + 2 end", tokens("#define A 1 + \\\n 2\nA end"));
        same("yes", tokens("#if defined(A) && !defined B && A * 2 == 6\nyes\n#else\nno\n#endif", Map.of("A", "3"), Map.of()));
        same("two", tokens("#if 0\none\n#elif 1\ntwo\n#elif 1\nthree\n#else\nfour\n#endif"));
        same("four", tokens("#if 0\n#if 1\none\n#endif\n#elif UNKNOWN\nthree\n#else\nfour\n#endif"));
        same("1", tokens("#if (0x10 >> 2) == 4 && (5 % 3 | 1) == 3 && -1 < 0u && ~0 == -1 && (1 || 1 / 1)\n1\n#endif"));
        check(tokens("#if 1 / 0\n1\n#endif").startsWith("!"), "division by zero");
        same("( ( x ) * ( x ) )", tokens("#define SQ(a) ((a) * (a))\nSQ(x)"));
        same("SQ + 1", tokens("#define SQ(a) ((a) * (a))\nSQ + 1"));
        same("f ( a , ( b , c ) )", tokens("#define G(x, y) f(x, y)\nG(a, (b, c))"));
        same("x + 1", tokens("#define x x + 1\nx"));                               // a macro does not expand inside itself
        same("ab_c", tokens("#define J(a) a ## _c\nJ(ab)"));
        same("fx1_tint", tokens("#define P(a, b) fx##a##_##b\nP(1, tint)"));
        same("vN v3 v", tokens("#define N 3\n#define A(x) v##x\n#define B(x) A(x)\nA(N) B(N) A()"));      // arguments beside ## stay as written
        same("layout ( location = 4 ) out vec4 x ;", tokens("#define O(l, t, n) layout(location = l) out t n\n#define V O\nV(4, vec4, x);"));     // the arguments come from outside
        same("f ( 2 * ( f ( 2 * ( z ) ) ) )", tokens("#define f(a) f(2 * (a))\nf(f(z))"));
        same("ok 5", tokens("#version 330\n#if __VERSION__ == 330 && VULKAN == 100 && GL_core_profile && defined(GL_ARB_separate_shader_objects) && defined __LINE__\nok\n#endif\n__LINE__"));
        check(tokens("#version 330\n#define A(x) x x x x x x x x\nA(A(A(A(A(A(A(A(A(A(A(1)))))))))))").startsWith("!"), "endless growth");
        same("f ( 1 , 2 )", tokens("#define H(a, b) f(a, b)\nH(1,\n  2)"));                // arguments over several lines
        same("in one", tokens("#include <x:one.glsl>\none", Map.of(), Map.of("x:one.glsl", "#ifndef G\n#define G\nin\n#endif")));
        same("in end", tokens("#include <x:one.glsl>\n#include <x:one.glsl>\nend", Map.of(), Map.of("x:one.glsl", "#ifndef G\n#define G\nin\n#endif")));
        check(tokens("#include <x:self.glsl>", Map.of(), Map.of("x:self.glsl", "#include <x:self.glsl>")).startsWith("!"), "endless include");
        for (String broken : List.of("#include <a:b>", "#if 1", "#endif", "#else", "#if (\n#endif", "#define F(a) a\nF(", "#moj_import <a>", "#error x", "#ifdef\n#endif",
                "#define A 1\n#define A 2", "#if 1\n#else\n#else\n#endif", "#if defined\n#endif")) check(tokens(broken).startsWith("!"), broken);
        same("ok", tokens("#if 0\n#moj_import <a>\n#error x\n#include <gone>\n#endif\nok"));
        Preprocessor p = Preprocessor.run("#version 330 core\n#define A\n#undef A\n#define B 1", "t", Map.of("C", ""), id -> null);
        same("330 core [A, B] [C, B]", p.version + " " + p.profile + " " + new java.util.TreeSet<>(p.touched.keySet()) + " " + p.macros.keySet().stream().filter(n -> n.length() == 1).toList());
        same("out.x : 3", Token.read("a\n/*\n*/ out.x", "f").stream().filter(t -> t.is("out")).map(t -> t.text() + ".x : " + t.line()).findFirst().orElse(""));
    }

    private static String symbols(String source) {
        Unit unit = Unit.parse(Preprocessor.run(source, "t", Map.of(), id -> null).output);
        return (unit.failures.isEmpty() ? "" : "! ") + unit.symbols.stream().map(s -> s.kind().name().toLowerCase(java.util.Locale.ROOT) + " " + s.type() + " " + s.path()
            + (s.array() > 0 ? "*" + s.array() : "") + (s.location() >= 0 ? "@" + s.location() : "") + (s.signature().isEmpty() || s.kind() == Unit.Kind.MEMBER ? "" : "(" + s.signature() + ")")).collect(Collectors.joining("; "));
    }

    private static void declarations() {
        same("input vec3 p@0; output uvec4 w*5@4", symbols("layout(location = 0) in vec3 p; layout(location=4) flat out uvec4 w[5];"));
        same("global int N; output vec4 a*3@2; output vec4 b@2", symbols("const int N = 3; layout(location = 2) out vec4 a[N], b;"));
        same("block block ; member mat4 M; member vec4[2] v; global float x", symbols("layout(std140) uniform B { layout(row_major) mat4 M; highp vec4 v[2]; }; float x = f(1, 2) * 3.;"));
        same("block block b; member float b.t", symbols("uniform B { float t; } b;"));
        same("uniform sampler2D s; uniform sampler2D t", symbols("uniform sampler2D s, t;"));
        same("function void main; prototype vec2 g(vec2,float[2]); function float g(vec2,int)",
            symbols("void main() { if (true) { } } vec2 g(const in vec2 a, float b[2]); float g(inout vec2, int i) { return 1.; }"));
        same("struct struct S; global S s; function S make(void[2])".replace("(void[2])", ""), symbols("struct S { float a; }; S s = S(1.); S make(void) { return s; }"));
        same("function float[2] pair", symbols("precision highp float; invariant gl_Position; ; float[2] pair() { return float[2](1., 2.); }"));
        same("global int N; struct struct S; output S s@4; output vec4 t*6@9", symbols("const int N = 1 + 1; struct S { vec4 a, b[N]; mat3 c; }; layout(location=4) out S s; layout(location=9) out vec4[N] t[N + 1];"));
        same("block block fx; output vec4 fx.a@4(Fx); output mat3 fx.b@5(Fx); output float fx.c@9(Fx)", symbols("out Fx { layout(location = 4) vec4 a; mat3 b; layout(location = 9) flat float c; } fx;"));
        same("global float f; global uint p; global int n", symbols("const float f = 1e3; const uint p = 0x9E3779B1u; const int n = 08;"));
        for (var one : Map.of("struct material { vec4 a; }; layout(location=1) out material v;", 1, "struct S { vec4 a, b[2]; mat3 c; }; layout(location=1) out S v;", 6,
                "layout(location=1) out vec4[3] v[2];", 6, "layout(location=1) out mat3x4 v;", 3, "layout(location=1) out dmat3 v;", 6, "layout(location=1) flat out dvec3 v;", 2).entrySet()) {
            same(one.getValue(), Unit.parse(Preprocessor.run(one.getKey(), "t", Map.of(), id -> null).output).find("v").slots());
        }
        for (String broken : List.of("layout(location = 1) out Unknown v;", "uniform sampler2D s in vec2 a;", "void main() {", "vec3", "layout(location=0", "= 3;", "layout(location = 1) in vec2 a[M];")) check(symbols(broken).startsWith("!"), broken + " → " + symbols(broken));
        Unit unit = Unit.parse(Token.read("layout(early_fragment_tests) in; layout(location=1) in mat3 m; layout(location=9) centroid in vec2 c;", "t").stream().filter(t -> t.kind() != Token.Kind.END).toList());
        check(unit.layouts.contains("early_fragment_tests") && unit.find("m").slots() == 3 && !unit.find("c").smooth() && unit.find("m").smooth(), "layouts");
    }

    private static void json() {
        String text = "{\"a\": [1, 2.50, -3e2], \"文字\": {\"b\\n\\u00e9\\\"\": null}, \"c\": [true, {\"d\": \"\\\\\"}], \"e\": []}";
        Object value = Json.parse(text);
        same(value, Json.parse(Json.write(value)));
        same(value, Json.parse("\uFEFF" + text));
        for (String broken : List.of("", "{", "{\"a\"}", "[1,]", "[1 2]", "\"\\x\"", "nul", "{} x", "\"", "\"\\u12\"", "[".repeat(3000))) {
            try { Json.parse(broken); } catch (IllegalArgumentException expected) { ++checks; continue; }
            throw new AssertionError(broken);
        }
    }

    private static void metadata() {
        Adapter adapter = Adapter.of("26.3");
        check(Adapter.of("26.2") == null, "unknown client");
        String pack = "\"pack\": {\"description\": \"x\", \"min_format\": 97, \"max_format\": 97}";
        Meta plain = Meta.parse(("{" + pack + "}").getBytes(StandardCharsets.UTF_8));
        check(plain.supports(adapter) && plain.broken() == null && plain.active(adapter).isEmpty(), "plain");      // 97 as a maximum means 97.*
        check(!Meta.parse("{\"pack\": {\"min_format\": 97, \"max_format\": [97, 0]}}".getBytes(StandardCharsets.UTF_8)).supports(adapter), "97.0 is not 97.1");
        Meta with = plain.with("m", adapter);
        same(List.of("m"), with.active(adapter));
        check(with.last("m") && new String(with.bytes(), StandardCharsets.UTF_8).equals(new String(with.with("m", adapter).bytes(), StandardCharsets.UTF_8)), "twice");
        same(new String(plain.bytes(), StandardCharsets.UTF_8), new String(with.with("m", null).bytes(), StandardCharsets.UTF_8));
        record Case(String entries, boolean good, String active) { }
        for (Case c : List.of(
                new Case("{\"directory\":\"a\",\"min_format\":97,\"max_format\":97}", true, "[a]"),
                new Case("{\"directory\":\"a\",\"min_format\":[97,2],\"max_format\":99}", true, "[]"),
                new Case("{\"directory\":\"a\",\"min_format\":96,\"max_format\":[97,0]}", true, "[]"),
                new Case("{\"directory\":\"a\",\"formats\":[34,64]}", true, "[]"),
                new Case("{\"directory\":\"a\",\"formats\":34},{\"directory\":\"b\",\"min_format\":97,\"max_format\":97,\"formats\":97}", true, "[b]"),
                new Case("{\"directory\":\"a\",\"formats\":34},{\"directory\":\"b\",\"min_format\":97,\"max_format\":97}", false, ""),
                new Case("{\"directory\":\"b\",\"min_format\":97,\"max_format\":97,\"formats\":97}", false, ""),
                new Case("{\"directory\":\"b\",\"min_format\":60,\"max_format\":97,\"formats\":[60,64]}", true, "[b]"),
                new Case("{\"directory\":\"b\",\"min_format\":60,\"max_format\":97,\"formats\":[60,97]}", true, "[b]"),
                new Case("{\"directory\":\"b\",\"min_format\":60,\"max_format\":97,\"formats\":[60,80]}", false, ""),
                new Case("{\"directory\":\"b\",\"formats\":[60,97]}", false, ""),
                new Case("{\"directory\":\"b\",\"min_format\":97.5,\"max_format\":98}", false, ""),
                new Case("{\"min_format\":97,\"max_format\":98}", false, ""), new Case("7", false, ""))) {
            Meta meta = Meta.parse(("{" + pack + ",\"overlays\":{\"entries\":[" + c.entries + "]}}").getBytes(StandardCharsets.UTF_8));
            check((meta.broken() == null) == c.good, c + " → " + meta.broken());
            if (!c.good) continue;
            same(c.active, meta.active(adapter).toString());
            Meta ours = meta.with("m", adapter);
            check(ours.broken() == null && ours.last("m") && ours.active(adapter).contains("m"), c + " → " + ours.broken());
        }
    }

    // ---- Small shaders ----

    private static final String ATTRIBUTES = "layout(location=0) in vec3 Position;\nlayout(location=1) in vec4 Color;\nlayout(location=2) in vec2 UV0;\n";
    private static final String DISTANCES = "layout(location=0) %1$s float sphericalVertexDistance;\nlayout(location=1) %1$s float cylindricalVertexDistance;\nlayout(location=2) %1$s vec4 vertexColor;\nlayout(location=5) %1$s vec2 texCoord0;\n";

    /** Files of a module which works without a client. The plugin tests use it too. */
    public static Map<String, String> module() {
        Map<String, String> out = new TreeMap<>();
        out.put("modelui/module.json", "{\"module\": 1, \"client\": \"26.3\", \"protocol\": \"0\"}");
        String home = "modelui/vanilla/core/";
        out.put(home + "text.vsh", "#version 330\n" + ATTRIBUTES + "layout(location=3) out vec2 texCoord0;\nvoid main() {\n    texCoord0 = UV0;\n}\n");
        out.put(home + "text.fsh", "#version 330\nuniform sampler2D Sampler0;\nlayout(location=3) in vec2 texCoord0;\nlayout(location=0) out vec4 fragColor;\nvoid main() {}\n");
        out.put(home + "item.vsh", "#version 330\n" + ATTRIBUTES + "layout(location=6) in vec3 Normal;\n" + DISTANCES.formatted("out") + "layout(location=3) out vec4 lightMapColor;\nlayout(location=4) out vec4 overlayColor;\nvoid main() {}\n");
        out.put(home + "item.fsh", "#version 330\nuniform sampler2D Sampler0;\n" + DISTANCES.formatted("in") + "layout(location=3) in vec4 lightMapColor;\nlayout(location=4) in vec4 overlayColor;\nlayout(location=0) out vec4 fragColor;\nvoid main() {}\n");
        out.put(home + "rendertype_outline.vsh", "#version 330\n" + ATTRIBUTES + "layout(location=0) out vec4 vertexColor;\nvoid main() {}\n");
        out.put(home + "rendertype_outline.fsh", "#version 330\nuniform sampler2D Sampler0;\nlayout(location=0) in vec4 vertexColor;\nlayout(location=0) out vec4 fragColor;\nvoid main() {}\n");
        Map.of("globals", "uniform Globals { float GameTime; };", "projection", "uniform Projection { mat4 ProjMat; };",
            "dynamictransforms", "uniform DynamicTransforms { mat4 ModelViewMat; vec4 ColorModulator; };",
            "light", "uniform Lighting { vec3 Light0_Direction; vec3 Light1_Direction; };\nvec4 minecraft_mix_light(vec3 a,vec3 b,vec3 n,vec4 c) { return c; }",
            "fog", "uniform Fog { vec4 FogColor; float FogEnvironmentalStart; float FogEnvironmentalEnd; float FogRenderDistanceStart; float FogRenderDistanceEnd; };\n"
                + "vec4 apply_fog(vec4 c,float a,float b,float d,float e,float f,float g,vec4 h) { return c; }\nfloat fog_spherical_distance(vec3 p) { return 0.; }\nfloat fog_cylindrical_distance(vec3 p) { return 0.; }")
            .forEach((name, text) -> out.put("modelui/vanilla/include/" + name + ".glsl", "#ifndef G_" + name + "\n#define G_" + name + "\n" + text + "\n#endif\n"));
        for (String carrier : List.of("text", "item", "outline")) for (String stage : List.of("vertex", "fragment")) {
            String all = Stream.of("globals", "dynamictransforms", "projection", "light", "fog").map(n -> "#ifndef LAB_HAS_" + n.toUpperCase(java.util.Locale.ROOT) + "\n#include <minecraft:" + n + ".glsl>\n#endif\n").collect(Collectors.joining());
            out.put("assets/modelui/shaders/include/entry_" + carrier + "_" + stage + ".glsl", all + "#ifndef LAB_ATLAS_DECLARED\nuniform sampler2D Sampler0;\n#endif\nvec2 labCore(vec2 step) { return fract(step); }\nvoid main() { labBaseMain(); }\n");
        }
        return out;
    }

    private static void write(Path root, Map<String, String> files) throws IOException {
        for (var file : files.entrySet()) {
            Path path = root.resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, file.getValue());
        }
    }

    private static Map<String, String> read(Path root) throws IOException {
        Map<String, String> out = new TreeMap<>();
        Module.read(root).forEach((name, data) -> out.put(name, new String(data, StandardCharsets.ISO_8859_1)));
        return out;
    }

    private interface Test { void run(Path folder) throws Exception; }

    private static void folder(Test test) throws Exception {
        Path folder = Files.createTempDirectory("modelui-composer-");
        try { test.run(folder); } finally {
            try (Stream<Path> files = Files.walk(folder)) { for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file); }
        }
    }

    private static final String META = "{\"pack\": {\"description\": \"x\", \"min_format\": 97, \"max_format\": 97}}";

    private static void injection() throws Exception {
        Map<String, String> module = module();
        Adapter adapter = Adapter.of("26.3");
        Preprocessor.Includes includes = id -> module.get(id.startsWith("modelui:") ? "assets/modelui/shaders/include/" + id.substring(8) : "modelui/vanilla/include/" + id.substring(10));
        Adapter.Program text = adapter.programs.get("core/text");
        String vsh = module.get("modelui/vanilla/core/text.vsh"), fsh = module.get("modelui/vanilla/core/text.fsh");
        for (String end : List.of("", "\n", "\n\n", "\r\n", " // no line end", "\n// ends with \\")) for (String line : List.of("\n", "\r\n")) {
            String base = (vsh.stripTrailing() + end).replace("\r\n", "\n").replace("\n", line);
            Injector.Pair pair = Injector.compose(adapter, text, base, fsh, includes);
            check(!pair.failed(), pair.problems());
            same(base, Injector.strip(pair.vertex()));
            same(fsh, Injector.strip(pair.fragment()));
            check(Injector.strip(pair.vertex().replace("UV0;", "UV0 ;")) == null && Injector.strip(pair.vertex().replace("epilogue", "epilog")) == null, "edited");
            check(Injector.compose(adapter, text, pair.vertex(), pair.fragment(), includes).problems().stream().anyMatch(p -> p.code().equals("injected")), "wrapped twice");
        }
        same(vsh, Injector.strip(vsh));
        String version = "#version 330";
        Injector.Pair bare = Injector.compose(adapter, text, "// first\n  # version 330 core // x\n" + vsh.substring(version.length() + 1), fsh, includes);
        check(!bare.failed() && bare.vertex().startsWith("// first\n  # version 330 core // x\n// >>>"), bare.problems());
        // Macros of the base end before the renderer starts, but only those which it mentions.
        Injector.Pair macros = Injector.compose(adapter, text, vsh.replace("void main", "#define step 1\n#define unrelated 2\nvoid main"), fsh, includes);
        check(!macros.failed() && macros.vertex().contains("#undef step\n") && !macros.vertex().contains("#undef unrelated"), macros.vertex());
        for (String name : List.of("float fract;", "vec2 fract(vec2 a) { return a; }")) {
            Injector.Pair pair = Injector.compose(adapter, text, vsh.replace("void main", name + "\nvoid main"), fsh, includes);
            check(pair.failed() && pair.problems().getFirst().code().equals("builtin"), pair.problems());
        }
        Injector.Pair missing = Injector.compose(adapter, text, vsh.replace("layout(location=1) in vec4 Color;\n", ""), fsh, includes);
        check(!missing.failed() && missing.vertex().contains("layout(location=1) in vec4 labBaseColor;"), missing.problems());
    }

    private static void rollback() throws Exception {
        folder(folder -> {
            Path pack = folder.resolve("pack"), home = folder.resolve("module");
            write(home, module());
            write(pack, Map.of("pack.mcmeta", META, "assets/a/b.txt", "b"));
            Composer composer = new Composer(Module.open(home), List.of(), null);
            Plan plan = composer.inject(pack, false);
            check(plan.ready(), plan.report());
            Map<String, String> before = read(pack);
            // A folder where a file has to go stops the writing in the middle.
            Path wall = pack.resolve("modelui_26_3/modelui.json/in the way");
            Files.createDirectories(wall);
            boolean stopped = false;
            try { plan.apply(pack); } catch (IOException expected) { stopped = true; }
            check(stopped, "should have failed");
            Files.delete(wall);
            Files.delete(wall.getParent());
            Files.delete(wall.getParent().getParent());
            same(before, read(pack));
            try (Stream<Path> files = Files.walk(pack)) { same(5L, files.count()); }      // no empty folders left either
            plan.apply(pack);
            check(plan.unchanged(pack) && composer.inject(pack, false).unchanged(pack), "repeat");
            Map<String, String> written = read(pack);
            // The same while an existing injection is replaced and old files go away.
            Map<String, String> smaller = module();
            smaller.put("assets/modelui/extra.txt", "x");
            smaller.put("assets/modelui/shaders/include/entry_text_vertex.glsl", smaller.get("assets/modelui/shaders/include/entry_text_vertex.glsl") + "// new\n");
            write(home, smaller);
            Plan update = new Composer(Module.open(home), List.of(), null).inject(pack, false);
            check(update.ready() && !update.unchanged(pack), update.report());
            Files.createDirectories(pack.resolve("modelui_26_3/assets/modelui/extra.txt/x"));
            stopped = false;
            try { update.apply(pack); } catch (IOException expected) { stopped = true; }
            Files.delete(pack.resolve("modelui_26_3/assets/modelui/extra.txt/x"));
            Files.delete(pack.resolve("modelui_26_3/assets/modelui/extra.txt"));
            check(stopped, "should have failed");
            same(written, read(pack));
            update.apply(pack);
            check(Files.exists(pack.resolve("modelui_26_3/assets/modelui/extra.txt")), "extra");
            Files.delete(home.resolve("assets/modelui/extra.txt"));
            new Composer(Module.open(home), List.of(), null).inject(pack, false).apply(pack);
            check(!Files.exists(pack.resolve("modelui_26_3/assets/modelui/extra.txt")), "stale file");
            composer.remove(pack).apply(pack);
            same(before, read(pack));
        });
    }

    /** Random damage must end in a report, never in an exception, an endless loop or a changed base. */
    private static void fuzz() {
        Map<String, String> module = module();
        Adapter adapter = Adapter.of("26.3");
        Preprocessor.Includes includes = id -> module.get(id.startsWith("modelui:") ? "assets/modelui/shaders/include/" + id.substring(8) : "modelui/vanilla/include/" + id.substring(10));
        Random random = new Random(7);
        String[] scraps = {"{", "}", "(", ")", ";", "\n#if 1\n", "\n#endif\n", "\n#else\n", "/*", "*/", "//", "\\\n", "\"", "#", "[", "]", ",", "\n#define main x\n", "layout(", "main", "\r", "\u0000", "é",
            "in", "vec4", "=", "##", "\n#define vec2(a) a##a a\n", "\n#define out in\n", "[2]", "const int N = 1e3;", "struct S { vec4 a[3]; } s;", "uniform B { vec4 c; } b;", "\n#include <minecraft:fog.glsl>\n", "\n#undef main\n", "struct", "0x", "1e+"};
        int accepted = 0;
        for (int n = 0; n < 6000; ++n) {
            Adapter.Program program = new ArrayList<>(adapter.programs.values()).get(random.nextInt(3));
            String[] texts = {module.get("modelui/vanilla/" + program.name() + ".vsh"), module.get("modelui/vanilla/" + program.name() + ".fsh")};
            int s = random.nextInt(2);
            StringBuilder text = new StringBuilder(texts[s]);
            for (int k = random.nextInt(3); k >= 0; --k) {
                int at = random.nextInt(text.length());
                switch (random.nextInt(3)) {
                    case 0 -> text.delete(at, Math.min(text.length(), at + 1 + random.nextInt(12)));
                    case 1 -> text.insert(at, scraps[random.nextInt(scraps.length)]);
                    default -> text.insert(at, text.substring(at, Math.min(text.length(), at + random.nextInt(60))));
                }
                if (text.isEmpty()) text.append(' ');
            }
            texts[s] = text.toString();
            Injector.Pair pair;
            try {
                pair = Injector.compose(adapter, program, texts[0], texts[1], includes);
            } catch (RuntimeException error) {
                throw new AssertionError("seed " + n + "\n" + texts[s], error);
            }
            ++checks;
            if (pair.failed()) { check(pair.vertex() == null && !pair.problems().isEmpty(), "result in spite of an error"); continue; }
            ++accepted;
            same(texts[0], Injector.strip(pair.vertex()));
            same(texts[1], Injector.strip(pair.fragment()));
        }
        check(accepted > 300 && accepted < 5000, "accepted " + accepted);
    }
}
