package lab.modelui.composer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Everything one run found out, for people and for scripts. */
public final class Report {
    /** origins tells for both files whether the base is vanilla or a file of the pack. */
    record Row(String program, Map<String, String> origins, Map<String, String> bindings, List<Problem> problems, boolean composed) { }

    String title, good = "已合成", bad = "未合成";
    final List<Row> rows = new ArrayList<>();
    final List<Problem> general = new ArrayList<>();
    String compile = "未执行，没有提供客户端的 LWJGL 库", state = "";

    Report(String title) { this.title = title; }

    public List<Problem> problems() {
        List<Problem> out = new ArrayList<>(general);
        rows.forEach(row -> out.addAll(row.problems()));
        return out;
    }

    public boolean failed() { return problems().stream().anyMatch(p -> p.level() == Problem.Level.ERROR); }

    @Override public String toString() {
        StringBuilder out = new StringBuilder(title).append('\n');
        for (Row row : rows) {
            out.append("  ").append(row.composed() ? good + "  " : bad + "  ").append(row.program()).append("  基础  ");
            out.append(String.join("、", row.origins().entrySet().stream().map(e -> e.getKey() + " ← " + e.getValue()).toList())).append('\n');
            if (!row.bindings().isEmpty()) out.append("          绑定  ").append(row.bindings()).append('\n');
        }
        for (Problem p : problems()) out.append("  ").append(p).append('\n');
        out.append("  编译验证  ").append(compile).append('\n');
        if (!state.isEmpty()) out.append("  ").append(state).append('\n');
        return out.toString();
    }

    public String json() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", title);
        out.put("ok", !failed());
        out.put("state", state);
        out.put("compile", compile);
        List<Object> programs = new ArrayList<>();
        for (Row row : rows) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("program", row.program());
            one.put("composed", row.composed());
            one.put("base", new TreeMap<>(row.origins()));
            one.put("bindings", row.bindings());
            one.put("problems", row.problems().stream().map(Report::problem).toList());
            programs.add(one);
        }
        out.put("programs", programs);
        out.put("problems", general.stream().map(Report::problem).toList());
        return Json.write(out);
    }

    private static Object problem(Problem p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("level", p.level().name().toLowerCase(java.util.Locale.ROOT));
        out.put("code", p.code());
        out.put("where", p.where());
        out.put("message", p.message());
        out.put("hint", p.hint());
        return out;
    }
}
