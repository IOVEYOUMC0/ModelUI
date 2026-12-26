package lab.modelui.composer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Runs the GLSL preprocessor for one set of pipeline defines, with includes resolved the way the 26.3 client does. */
final class Preprocessor {
    record Macro(List<String> parameters, List<Token> body) {
        boolean same(Macro other) {
            return other != null && java.util.Objects.equals(parameters, other.parameters)
                && body.stream().map(Token::text).toList().equals(other.body.stream().map(Token::text).toList());
        }
    }

    interface Includes {
        /** Text of an include such as minecraft:fog.glsl, null when no pack has it. */
        String get(String id);
    }

    private static final int DEPTH = 32, LIMIT = 400_000;
    /** Extensions for which the client's ShaderC defines GL_name as 1, whatever the device can do. Read from the library itself. */
    static final List<String> EXTENSIONS = List.of((
        "AMD_gcn_shader AMD_gpu_shader_half_float AMD_gpu_shader_half_float_fetch AMD_gpu_shader_int16 AMD_shader_ballot AMD_shader_explicit_vertex_parameter "
        + "AMD_shader_fragment_mask AMD_shader_image_load_store_lod AMD_shader_trinary_minmax AMD_texture_gather_bias_lod ARB_compute_shader "
        + "ARB_derivative_control ARB_draw_instanced ARB_enhanced_layouts ARB_explicit_attrib_location ARB_explicit_uniform_location "
        + "ARB_fragment_coord_conventions ARB_fragment_shader_interlock ARB_gpu_shader5 ARB_gpu_shader_fp64 ARB_gpu_shader_int64 ARB_post_depth_coverage "
        + "ARB_sample_shading ARB_separate_shader_objects ARB_shader_atomic_counters ARB_shader_ballot ARB_shader_bit_encoding ARB_shader_draw_parameters "
        + "ARB_shader_group_vote ARB_shader_image_load_store ARB_shader_image_size ARB_shader_stencil_export ARB_shader_storage_buffer_object "
        + "ARB_shader_texture_image_samples ARB_shader_texture_lod ARB_shading_language_420pack ARB_shading_language_packing ARB_sparse_texture2 "
        + "ARB_sparse_texture_clamp ARB_tessellation_shader ARB_texture_cube_map_array ARB_texture_gather ARB_texture_multisample ARB_texture_query_lod "
        + "ARB_texture_rectangle ARB_uniform_buffer_object ARB_vertex_attrib_64bit ARB_viewport_array EXT_bfloat16 EXT_buffer_reference EXT_buffer_reference2 "
        + "EXT_control_flow_attributes EXT_control_flow_attributes2 EXT_debug_printf EXT_demote_to_helper_invocation EXT_device_group EXT_float_e4m3 "
        + "EXT_fragment_invocation_density EXT_fragment_shader_barycentric EXT_fragment_shading_rate EXT_integer_dot_product EXT_maximal_reconvergence "
        + "EXT_mesh_shader EXT_multiview EXT_nonuniform_qualifier EXT_null_initializer EXT_post_depth_coverage EXT_ray_cull_mask EXT_ray_flags_primitive_culling "
        + "EXT_ray_query EXT_ray_tracing EXT_ray_tracing_position_fetch EXT_samplerless_texture_functions EXT_scalar_block_layout EXT_shader_16bit_storage "
        + "EXT_shader_8bit_storage EXT_shader_atomic_float EXT_shader_atomic_float2 EXT_shader_atomic_int64 EXT_shader_explicit_arithmetic_types "
        + "EXT_shader_explicit_arithmetic_types_float16 EXT_shader_explicit_arithmetic_types_float32 EXT_shader_explicit_arithmetic_types_float64 "
        + "EXT_shader_explicit_arithmetic_types_int16 EXT_shader_explicit_arithmetic_types_int32 EXT_shader_explicit_arithmetic_types_int64 "
        + "EXT_shader_explicit_arithmetic_types_int8 EXT_shader_image_int64 EXT_shader_image_load_formatted EXT_shader_integer_mix "
        + "EXT_shader_non_constant_global_initializers EXT_shader_quad_control EXT_shader_realtime_clock EXT_shader_subgroup_extended_types_int8 "
        + "EXT_shared_memory_block EXT_spirv_intrinsics EXT_subgroup_uniform_control_flow EXT_terminate_invocation EXT_texture_array "
        + "GOOGLE_cpp_style_line_directive GOOGLE_include_directive INTEL_shader_integer_functions2 KHR_blend_equation_advanced KHR_cooperative_matrix "
        + "KHR_shader_subgroup_arithmetic KHR_shader_subgroup_ballot KHR_shader_subgroup_basic KHR_shader_subgroup_clustered KHR_shader_subgroup_quad "
        + "KHR_shader_subgroup_shuffle KHR_shader_subgroup_shuffle_relative KHR_shader_subgroup_vote NV_compute_shader_derivatives "
        + "NV_conservative_raster_underestimation NV_cooperative_matrix NV_cooperative_matrix2 NV_fragment_shader_barycentric NV_geometry_shader_passthrough "
        + "NV_integer_cooperative_matrix NV_mesh_shader NV_ray_tracing NV_ray_tracing_motion_blur NV_sample_mask_override_coverage NV_shader_atomic_int64 "
        + "NV_shader_invocation_reorder NV_shader_sm_builtins NV_shader_subgroup_partitioned NV_shader_texture_footprint NV_shading_rate_image NV_viewport_array2 "
        + "QCOM_image_processing QCOM_image_processing2 QCOM_tile_shading").split(" "));

    final List<Token> output = new ArrayList<>();
    final Map<String, Macro> macros = new LinkedHashMap<>();
    final Set<String> included = new LinkedHashSet<>();
    final List<String> failures = new ArrayList<>();
    /** Every name the source itself defines or undefines, with the file which did so last. */
    final Map<String, String> touched = new HashMap<>();
    final Map<String, String> extensions = new LinkedHashMap<>();
    Map<String, String> rasterScope;
    int version;
    private boolean flooded;
    String profile = "";

    private final Includes includes;
    private final String root;
    private final boolean continued;

    private Preprocessor(Includes includes, String root, boolean continued) { this.includes = includes; this.root = root; this.continued = continued; }

    static Preprocessor run(String source, String file, Map<String, String> defines, Includes includes) {
        Preprocessor p = new Preprocessor(includes, file, Token.continues(source));
        defines.forEach((name, value) -> p.macros.put(name, new Macro(null, body(Token.read(value, "<pipeline>")))));
        p.file(Token.read(source, file, p.continued), 0);
        return p;
    }

    private static List<Token> body(List<Token> tokens) { return tokens.stream().filter(t -> t.kind() != Token.Kind.END).toList(); }

    private static final class Branch {
        boolean live, taken, last;
        final boolean outer;
        final Token start;
        Branch(boolean outer, boolean live, Token start) { this.outer = outer; this.live = live; this.taken = live; this.start = start; }
    }

    private void file(List<Token> tokens, int depth) {
        Deque<Branch> branches = new ArrayDeque<>();
        List<Token> plain = new ArrayList<>();
        int at = 0;
        while (at < tokens.size()) {
            int end = at;
            while (tokens.get(end).kind() != Token.Kind.END) ++end;
            List<Token> line = tokens.subList(at, end);
            at = end + 1;
            boolean live = branches.isEmpty() || branches.peek().outer && branches.peek().live;
            if (line.isEmpty() || !line.getFirst().is("#")) {
                if (live) plain.addAll(line);
                continue;
            }
            expand(plain, output);
            plain.clear();
            if (line.size() > 1) directive(line, live, branches, depth);
            if (flooded(output.size(), line.getFirst())) return;
        }
        expand(plain, output);
        for (Branch open : branches) failures.add(open.start.at() + " 的条件编译没有 #endif");
    }

    private void directive(List<Token> line, boolean live, Deque<Branch> branches, int depth) {
        Token name = line.get(1);
        List<Token> rest = line.subList(2, line.size());
        switch (name.text()) {
            case "if" -> branches.push(new Branch(live, live && truth(rest, name), name));
            case "ifdef", "ifndef" -> {
                if (rest.isEmpty()) failures.add(name.at() + " 缺少宏名");
                else branches.push(new Branch(live, live && known(rest.getFirst().text()) == name.is("ifdef"), name));
            }
            case "elif", "else" -> {
                Branch top = branches.peek();
                if (top == null || top.last) { failures.add(name.at() + " 多余的 #" + name.text()); return; }
                top.last = name.is("else");
                top.live = top.outer && !top.taken && (top.last || truth(rest, name));
                top.taken |= top.live;
            }
            case "endif" -> { if (branches.poll() == null) failures.add(name.at() + " 多余的 #endif"); }
            default -> { if (live) command(name, rest, depth); }
        }
    }

    private void command(Token name, List<Token> rest, int depth) {
        switch (name.text()) {
            case "define" -> define(name, rest);
            case "undef" -> {
                if (rest.isEmpty()) return;
                macros.remove(rest.getFirst().text());
                touched.put(rest.getFirst().text(), name.file());
            }
            case "include" -> {
                StringBuilder text = new StringBuilder();
                for (Token t : rest) text.append(t.text());
                String id = text.toString().replaceAll("^[<\"]|[>\"]$", "");
                if (!id.contains(":")) id = "minecraft:" + id;
                String source = includes.get(id);
                if (source == null) failures.add(name.at() + " 找不到 include " + id);
                else if (depth >= DEPTH) failures.add(name.at() + " include 嵌套过深 " + id);
                else {
                    if (id.equals("modelui:raster.glsl")) rasterScope = Map.copyOf(extensions);
                    included.add(id);
                    file(Token.read(source, id, continued), depth + 1);
                }
            }
            case "version" -> {
                if (!rest.isEmpty() && rest.getFirst().text().matches("[0-9]{3}")) version = Integer.parseInt(rest.getFirst().text());
                if (rest.size() > 1) profile = rest.get(1).text();
                predefine(name);
            }
            case "error" -> failures.add(name.at() + " 触发 #error");
            case "extension" -> {
                if (rest.size() != 3 || !rest.get(1).is(":")) {
                    failures.add(name.at() + " invalid #extension");
                    return;
                }
                String key = rest.getFirst().text(), mode = rest.getLast().text();
                if (!Set.of("enable", "disable", "require", "warn").contains(mode)
                    || key.equals("all") && !Set.of("disable", "warn").contains(mode))
                    failures.add(name.at() + " invalid extension behavior " + mode);
                if (key.equals("all")) extensions.clear();
                extensions.put(key, mode);
            }
            case "pragma", "line" -> { }
            default -> failures.add(name.at() + " 26.3 不认识的指令 #" + name.text());
        }
    }

    private boolean known(String name) { return macros.containsKey(name) || name.equals("__LINE__") || name.equals("__FILE__"); }

    /** What the compiler of the client defines on its own as soon as it knows the version. */
    private void predefine(Token at) {
        Map<String, String> values = new HashMap<>(Map.of("__VERSION__", Integer.toString(version), "VULKAN", "100", "GL_core_profile", "1", "GL_FRAGMENT_PRECISION_HIGH", "1",
            root.endsWith(".vsh") ? "GL_VERTEX_SHADER" : "GL_FRAGMENT_SHADER", "1"));
        for (String name : EXTENSIONS) values.put("GL_" + name, "1");
        values.forEach((name, value) -> macros.putIfAbsent(name, new Macro(null, List.of(new Token(Token.Kind.NUMBER, value, true, at.file(), at.line())))));
    }

    private void define(Token name, List<Token> rest) {
        if (rest.isEmpty() || !rest.getFirst().word()) { failures.add(name.at() + " 的 #define 缺少名字"); return; }
        String key = rest.getFirst().text();
        List<String> parameters = null;
        int body = 1;
        if (rest.size() > 1 && rest.get(1).is("(") && !rest.get(1).spaced()) {
            parameters = new ArrayList<>();
            for (body = 2; body < rest.size() && !rest.get(body).is(")"); ++body) if (!rest.get(body).is(",")) parameters.add(rest.get(body).text());
            ++body;
        }
        Macro macro = new Macro(parameters, List.copyOf(rest.subList(Math.min(body, rest.size()), rest.size())));
        Macro old = macros.put(key, macro);
        if (old != null && !macro.same(old)) failures.add(name.at() + " 用不同内容重复定义了宏 " + key);
        touched.put(key, name.file());
    }

    /** A token and the macros which it may not start again, because it came out of them. */
    private record Item(Token token, Set<String> hidden) { }

    /** A few macros inside each other can grow without end. After that nothing is expanded any more. */
    private boolean flooded(int size, Token at) {
        if (size > LIMIT && !flooded) failures.add(at.at() + " 展开后过大");
        return flooded |= size > LIMIT;
    }

    private void expand(List<Token> in, List<Token> out) {
        Deque<Item> todo = new ArrayDeque<>();
        for (Token token : in) todo.add(new Item(token, Set.of()));
        for (Item item : expand(todo)) out.add(item.token);
    }

    /** What a macro leaves behind is read again together with the tokens after it, which may supply its arguments. */
    private List<Item> expand(Deque<Item> todo) {
        List<Item> out = new ArrayList<>();
        while (!todo.isEmpty()) {
            Item item = todo.poll();
            Token token = item.token;
            Macro macro = token.word() && !item.hidden.contains(token.text()) ? macros.get(token.text()) : null;
            if (macro == null) {
                if (token.is("__LINE__") || token.is("__FILE__")) item = new Item(new Token(Token.Kind.NUMBER, token.is("__LINE__") ? Integer.toString(token.line()) : "0", true, token.file(), token.line()), Set.of());
                out.add(item);
                continue;
            }
            if (flooded(out.size() + todo.size(), token)) return out;
            Set<String> hidden = new HashSet<>(item.hidden);
            List<List<Item>> values = new ArrayList<>(List.of(new ArrayList<>()));
            if (macro.parameters() != null) {
                if (todo.isEmpty() || !todo.peek().token.is("(")) { out.add(item); continue; }
                int level = 0;
                do {
                    Item one = todo.poll();
                    if (one == null) { failures.add(token.at() + " 宏 " + token.text() + " 的括号不完整"); return out; }
                    if (one.token.is(")") && --level == 0) hidden.retainAll(one.hidden);
                    else if (one.token.is(",") && level == 1) values.add(new ArrayList<>());
                    else if (level > 0) values.getLast().add(one);
                    if (one.token.is("(")) ++level;
                } while (level > 0);
            }
            hidden.add(token.text());
            List<Item> body = paste(fill(macro, values));
            Map<Set<String>, Set<String>> merged = new java.util.IdentityHashMap<>();     // most of them share one set
            for (int i = body.size(); --i >= 0; ) {
                Item one = body.get(i);
                todo.push(new Item(one.token, one.hidden.isEmpty() ? hidden : merged.computeIfAbsent(one.hidden, old -> {
                    Set<String> all = new HashSet<>(old);
                    all.addAll(hidden);
                    return all;
                })));
            }
        }
        return out;
    }

    /** The body with its arguments. Those beside ## go in as they are written, all others expanded. */
    private List<Item> fill(Macro macro, List<List<Item>> values) {
        List<Token> body = macro.body();
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < body.size(); ++i) {
            Token t = body.get(i);
            int at = t.word() && macro.parameters() != null ? macro.parameters().indexOf(t.text()) : -1;
            if (at < 0) { out.add(new Item(t, Set.of())); continue; }
            List<Item> value = at < values.size() ? values.get(at) : List.of();
            boolean glued = i > 0 && body.get(i - 1).is("##") || i + 1 < body.size() && body.get(i + 1).is("##");
            if (!glued) out.addAll(expand(new ArrayDeque<>(value)));
            else if (value.isEmpty()) out.add(new Item(new Token(Token.Kind.MARK, "", true, t.file(), t.line()), Set.of()));
            else out.addAll(value);
            if (flooded(out.size(), t)) return out;
        }
        return out;
    }

    private static List<Item> paste(List<Item> body) {
        if (body.stream().noneMatch(v -> v.token.is("##"))) return body;
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < body.size(); ++i) {
            if (!body.get(i).token.is("##") || out.isEmpty() || i + 1 == body.size()) { out.add(body.get(i)); continue; }
            Token left = out.removeLast().token;
            String text = left.text() + body.get(++i).token.text();
            char first = text.isEmpty() ? ' ' : text.charAt(0);
            Token.Kind kind = Character.isLetter(first) || first == '_' ? Token.Kind.WORD : Character.isDigit(first) ? Token.Kind.NUMBER : Token.Kind.MARK;
            out.add(new Item(new Token(kind, text, left.spaced(), left.file(), left.line()), Set.of()));
        }
        out.removeIf(v -> v.token.text().isEmpty());
        return out;
    }

    // ---- #if expressions ----

    private boolean truth(List<Token> tokens, Token where) {
        List<Token> plain = new ArrayList<>(), full = new ArrayList<>();
        for (int i = 0; i < tokens.size(); ++i) {
            if (!tokens.get(i).is("defined")) { plain.add(tokens.get(i)); continue; }
            boolean open = i + 1 < tokens.size() && tokens.get(i + 1).is("(");
            int name = i + (open ? 2 : 1);
            if (name >= tokens.size()) { failures.add(where.at() + " 的 defined 不完整"); return false; }
            expand(plain, full);
            plain.clear();
            full.add(new Token(Token.Kind.NUMBER, known(tokens.get(name).text()) ? "1" : "0", true, where.file(), where.line()));
            i = name + (open ? 1 : 0);
        }
        expand(plain, full);
        try {
            return value(full, name -> 0L) != 0;     // an unknown name counts as zero
        } catch (IllegalArgumentException | ArithmeticException | IndexOutOfBoundsException error) {
            failures.add(where.at() + " 的条件表达式无法求值");
            return false;
        }
    }

    /** Value of a constant integer expression. Throws one of the exceptions above when it is none. */
    static long value(List<Token> tokens, java.util.function.Function<String, Long> names) {
        Expression e = new Expression(tokens, names);
        long value = e.binary(0);
        if (e.at != tokens.size()) throw new IllegalArgumentException();
        return value;
    }

    private static final class Expression {
        private static final List<List<String>> LEVELS = List.of(List.of("||"), List.of("&&"), List.of("|"), List.of("^"), List.of("&"),
            List.of("==", "!="), List.of("<", ">", "<=", ">="), List.of("<<", ">>"), List.of("+", "-"), List.of("*", "/", "%"));
        private final List<Token> tokens;
        private final java.util.function.Function<String, Long> names;
        private int at;

        Expression(List<Token> tokens, java.util.function.Function<String, Long> names) { this.tokens = tokens; this.names = names; }

        long binary(int level) {
            if (level == LEVELS.size()) return unary();
            long a = binary(level + 1);
            while (at < tokens.size() && tokens.get(at).kind() == Token.Kind.MARK && LEVELS.get(level).contains(tokens.get(at).text())) {
                String op = tokens.get(at++).text();
                long b = binary(level + 1);
                a = switch (op) {
                    case "||" -> a != 0 || b != 0 ? 1 : 0;
                    case "&&" -> a != 0 && b != 0 ? 1 : 0;
                    case "|" -> a | b; case "^" -> a ^ b; case "&" -> a & b;
                    case "==" -> a == b ? 1 : 0; case "!=" -> a != b ? 1 : 0;
                    case "<" -> a < b ? 1 : 0; case ">" -> a > b ? 1 : 0; case "<=" -> a <= b ? 1 : 0; case ">=" -> a >= b ? 1 : 0;
                    case "<<" -> a << b; case ">>" -> a >> b; case "+" -> a + b; case "-" -> a - b;
                    case "*" -> a * b; case "/" -> a / b; default -> a % b;
                };
            }
            return a;
        }

        private long unary() {
            Token t = tokens.get(at++);
            if (t.is("!")) return unary() == 0 ? 1 : 0;
            if (t.is("-")) return -unary();
            if (t.is("+")) return unary();
            if (t.is("~")) return ~unary();
            if (t.is("(")) {
                long value = binary(0);
                if (!tokens.get(at++).is(")")) throw new IllegalArgumentException();
                return value;
            }
            if (t.word()) {
                Long value = names.apply(t.text());
                if (value == null) throw new IllegalArgumentException(t.text());
                return value;
            }
            return Long.decode(t.text().replaceAll("[uUlL]+$", ""));
        }
    }
}
