package lab.modelui.composer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The global declarations of one preprocessed shader variant. Function bodies are skipped, not interpreted. */
final class Unit {
    enum Kind { INPUT, OUTPUT, UNIFORM, BLOCK, MEMBER, STRUCT, FUNCTION, PROTOTYPE, GLOBAL }

    /**
     * path is how code reaches the value, for example proj.ProjMat for a block with an instance name. array is the number of
     * elements, 0 for a single value. slots says how many locations it takes, -1 when that cannot be told.
     */
    record Symbol(Kind kind, String name, String path, String type, int array, int location, int slots, Set<String> qualifiers, String signature, Token at) {
        /** Known by its bare name everywhere in the file. */
        boolean global() { return path.equals(name); }
        boolean smooth() { return qualifiers.stream().noneMatch(Set.of("flat", "noperspective", "centroid", "sample")::contains); }
    }

    private static final Set<String> QUALIFIERS = Set.of("in", "out", "inout", "uniform", "const", "flat", "smooth", "noperspective", "centroid",
        "sample", "invariant", "precise", "highp", "mediump", "lowp", "buffer", "shared", "coherent", "volatile", "restrict", "readonly", "writeonly",
        "attribute", "varying", "patch");

    private static final Pattern MATRIX = Pattern.compile("(d?)mat([234])(?:x([234]))?"), SCALAR = Pattern.compile("float|double|int|uint|bool|[iubd]?vec[234]");

    final List<Symbol> symbols = new ArrayList<>();
    final List<String> failures = new ArrayList<>();
    final Set<String> layouts = new HashSet<>();    // such as early_fragment_tests
    private final Map<String, Long> constants = new HashMap<>();
    private final Map<String, Integer> structs = new HashMap<>();    // locations which one value takes
    private final List<Token> tokens;
    private int at;

    private Unit(List<Token> tokens) { this.tokens = tokens; }

    static Unit parse(List<Token> tokens) {
        Unit unit = new Unit(tokens);
        try {
            while (unit.at < tokens.size()) unit.declaration();
        } catch (IndexOutOfBoundsException error) {
            unit.failures.add((tokens.isEmpty() ? "空文件" : tokens.getLast().at()) + " 的声明不完整");
        }
        return unit;
    }

    Symbol find(String name) { return symbols.stream().filter(s -> s.name.equals(name) && s.kind != Kind.PROTOTYPE).findFirst().orElse(null); }
    List<Symbol> of(Kind kind) { return symbols.stream().filter(s -> s.kind == kind).toList(); }
    Symbol located(Kind kind, int location) { return of(kind).stream().filter(s -> s.location == location).findFirst().orElse(null); }

    private Token peek() { return tokens.get(at); }
    private Token next() { return tokens.get(at++); }
    private boolean take(String text) {
        if (at < tokens.size() && peek().is(text)) { ++at; return true; }
        return false;
    }

    private void declaration() {
        if (take(";")) return;
        if (take("precision")) { while (!next().is(";")) { } return; }
        Set<String> qualifiers = new HashSet<>();
        Map<String, List<Token>> layout = new LinkedHashMap<>();
        while (at < tokens.size()) {
            if (take("layout")) layout(layout);
            else if (QUALIFIERS.contains(peek().text())) qualifiers.add(next().text());
            else break;
        }
        if (at >= tokens.size()) return;
        if (take(";")) { layouts.addAll(layout.keySet()); return; }
        int location = number(layout.get("location"));
        Token first = next();
        if (!first.word()) {
            failures.add(first.at() + " 无法识别的全局声明，位于 " + first.text());
            recover();
            return;
        }
        if (first.is("struct")) {
            Token name = peek().is("{") ? first : next();
            int slots = 0;
            for (Member member : members()) slots = slots < 0 || member.slots < 0 ? -1 : slots + member.slots;
            if (name != first) symbols.add(new Symbol(Kind.STRUCT, name.text(), name.text(), "struct", 0, -1, -1, qualifiers, "", name));
            structs.put(name.text(), slots);
            if (!take(";")) declarators(name.text(), new Size("", 1), qualifiers, location);
            return;
        }
        if (peek().is("{")) {
            block(first, qualifiers, location);
            return;
        }
        if (peek().is(";") || peek().is(",")) {     // invariant gl_Position;
            while (!next().is(";")) { }
            return;
        }
        Size size = dimension();
        String type = first.text() + size.text;
        if (peek().word() && at + 1 < tokens.size() && tokens.get(at + 1).is("(")) {
            Token name = next();
            String signature = parameters();
            boolean body = peek().is("{");
            symbols.add(new Symbol(body ? Kind.FUNCTION : Kind.PROTOTYPE, name.text(), name.text(), type, 0, -1, -1, qualifiers, signature, name));
            if (body) skip("{", "}"); else if (!take(";")) recover();
            return;
        }
        declarators(first.text(), size, qualifiers, location);
    }

    private void layout(Map<String, List<Token>> out) {
        next();
        while (!peek().is(")")) {
            String key = next().text();
            List<Token> value = new ArrayList<>();
            if (take("=")) for (int depth = 0; depth > 0 || !peek().is(",") && !peek().is(")"); ) {
                Token t = next();
                if (t.is("(")) ++depth;
                if (t.is(")")) --depth;
                value.add(t);
            }
            out.put(key, value);
            take(",");
        }
        next();
    }

    private record Member(String type, Token name, int slots, int array, int location, Set<String> qualifiers) { }

    /** The declarations between the next braces. */
    private List<Member> members() {
        List<Member> out = new ArrayList<>();
        int open = at;
        skip("{", "}");
        int end = at;
        at = open + 1;
        while (at < end - 1) {
            Map<String, List<Token>> layout = new HashMap<>();
            Set<String> qualifiers = new HashSet<>();
            while (true) {
                if (take("layout")) layout(layout);
                else if (QUALIFIERS.contains(peek().text())) qualifiers.add(next().text());
                else break;
            }
            String type = next().text();
            Size each = dimension();
            int location = number(layout.get("location"));
            do {
                Token name = next();
                Size size = dimension();
                int slots = slots(type, each.count, size.count);
                out.add(new Member(type + each.text + size.text, name, slots, array(each, size), location, qualifiers));
                if (location >= 0 && slots > 0) location += slots;
            } while (take(","));
            if (!take(";")) break;
        }
        at = end;
        return out;
    }

    private void block(Token name, Set<String> qualifiers, int location) {
        List<Member> members = members();
        String instance = peek().word() ? next().text() : "";
        boolean many = !instance.isEmpty() && dimension().count != 1;
        if (!take(";")) recover();
        symbols.add(new Symbol(Kind.BLOCK, name.text(), instance, "block", 0, -1, -1, qualifiers, "", name));
        Kind kind = qualifiers.contains("in") ? Kind.INPUT : qualifiers.contains("out") ? Kind.OUTPUT : Kind.MEMBER;
        if (kind != Kind.MEMBER && many) failures.add(name.at() + " 不支持 in 或 out 块的数组 " + name.text());
        for (Member m : members) {
            String path = instance.isEmpty() ? m.name.text() : instance + "." + m.name.text();
            if (kind == Kind.MEMBER) {
                symbols.add(new Symbol(kind, m.name.text(), path, m.type, 0, -1, -1, qualifiers, name.text(), m.name));
                continue;
            }
            if (m.location >= 0) location = m.location;
            Set<String> all = new HashSet<>(qualifiers);
            all.addAll(m.qualifiers);
            varying(new Symbol(kind, m.name.text(), path, m.type, m.array, location, m.slots, all, name.text(), m.name));
            if (location >= 0 && m.slots > 0) location += m.slots;
        }
    }

    private void varying(Symbol symbol) {
        if (symbol.slots < 0 && !symbol.name.startsWith("gl_")) failures.add(symbol.at.at() + " 无法确定 " + symbol.type + " " + symbol.name + " 占用几个 location");
        symbols.add(symbol);
    }

    private void declarators(String type, Size each, Set<String> qualifiers, int location) {
        Kind kind = qualifiers.contains("in") ? Kind.INPUT : qualifiers.contains("out") ? Kind.OUTPUT : qualifiers.contains("uniform") ? Kind.UNIFORM : Kind.GLOBAL;
        do {
            Token name = next();
            Size size = dimension();
            Symbol symbol = new Symbol(kind, name.text(), name.text(), type, array(each, size), location, slots(type, each.count, size.count), qualifiers, "", name);
            if (kind == Kind.INPUT || kind == Kind.OUTPUT) varying(symbol); else symbols.add(symbol);
            if (take("=")) {
                int from = at, depth = 0;
                while (depth > 0 || !peek().is(";") && !peek().is(",")) {
                    Token t = next();
                    if (t.is("(") || t.is("{") || t.is("[")) ++depth;
                    if (t.is(")") || t.is("}") || t.is("]")) --depth;
                }
                Long value = qualifiers.contains("const") && type.matches("u?int") ? value(tokens.subList(from, at)) : null;
                if (value != null) constants.put(name.text(), value);
            }
        } while (take(","));
        if (!take(";")) {
            failures.add(peek().at() + " 的声明缺少分号，位于 " + peek().text());
            recover();
        }
    }

    // ---- Sizes ----

    /** Text and product of the dimensions behind a type or name. 1 without any, -1 when one is open or no constant. */
    private record Size(String text, int count) { }

    private Size dimension() {
        StringBuilder out = new StringBuilder();
        long count = 1;
        while (at < tokens.size() && peek().is("[")) {
            next();
            int from = at, depth = 0;
            while (depth > 0 || !peek().is("]")) {
                Token t = next();
                if (t.is("[")) ++depth;
                if (t.is("]")) --depth;
            }
            Long value = value(tokens.subList(from, at));
            count = value == null || value < 1 || value > 65536 || count < 0 || count > 65536 ? -1 : count * value;
            out.append('[');
            if (value != null) out.append(value); else for (Token t : tokens.subList(from, at)) out.append(t.text());
            out.append(']');
            next();
        }
        return new Size(out.toString(), count > 65536 ? -1 : (int) count);
    }

    private static int array(Size each, Size size) { return (each.text + size.text).isEmpty() || each.count < 0 || size.count < 0 ? 0 : each.count * size.count; }

    static boolean basic(String type) { return SCALAR.matcher(type).matches() || MATRIX.matcher(type).matches(); }

    /** Locations of a value which travels between two stages. */
    private int slots(String type, int each, int size) {
        int one = -1;
        Matcher matrix = MATRIX.matcher(type);
        if (structs.containsKey(type)) one = structs.get(type);
        else if (matrix.matches()) one = Integer.parseInt(matrix.group(2)) * (!matrix.group(1).isEmpty() && !"2".equals(matrix.group(3) == null ? matrix.group(2) : matrix.group(3)) ? 2 : 1);
        else if (type.matches("dvec[34]")) one = 2;
        else if (SCALAR.matcher(type).matches()) one = 1;
        return one < 0 || each < 0 || size < 0 ? -1 : one * each * size;
    }

    private Long value(List<Token> tokens) {
        try {
            return Preprocessor.value(tokens, constants::get);
        } catch (IllegalArgumentException | ArithmeticException | IndexOutOfBoundsException error) {
            return null;
        }
    }

    /** A constant which is not negative and fits an int, otherwise -1. */
    private int number(List<Token> tokens) {
        Long value = tokens == null ? null : value(tokens);
        return value == null || value < 0 || value > Integer.MAX_VALUE ? -1 : value.intValue();
    }

    private String parameters() {
        List<String> types = new ArrayList<>();
        next();
        List<Token> one = new ArrayList<>();
        for (int depth = 1; depth > 0; ) {
            Token t = next();
            if (t.is("(")) ++depth;
            if (t.is(")")) --depth;
            if (depth == 0 || t.is(",") && depth == 1) {
                List<Token> words = one.stream().filter(w -> !QUALIFIERS.contains(w.text())).toList();
                if (!words.isEmpty() && !words.getFirst().is("void")) {
                    String dimensions = words.stream().skip(1).filter(w -> !w.word()).map(Token::text).collect(Collectors.joining());
                    types.add(words.getFirst().text() + dimensions);
                }
                one.clear();
            } else one.add(t);
        }
        return String.join(",", types);
    }

    private void skip(String open, String close) {
        while (!peek().is(open)) ++at;
        int depth = 0;
        do {
            Token t = next();
            if (t.is(open)) ++depth;
            if (t.is(close)) --depth;
        } while (depth > 0);
    }

    private void recover() {
        int depth = 0;
        while (at < tokens.size()) {
            Token t = next();
            if (t.is("{")) ++depth;
            if (t.is("}") && --depth <= 0 || t.is(";") && depth == 0) return;
        }
    }
}
