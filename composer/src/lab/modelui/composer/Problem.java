package lab.modelui.composer;

/** One finding. Errors stop the composition, warnings and notes only travel into the report. */
public record Problem(Level level, String code, String where, String message, String hint) {
    public enum Level { ERROR, WARNING, NOTE }

    static Problem error(String code, String where, String message, String hint) { return new Problem(Level.ERROR, code, where, message, hint); }
    static Problem warning(String code, String where, String message, String hint) { return new Problem(Level.WARNING, code, where, message, hint); }
    static Problem note(String code, String where, String message) { return new Problem(Level.NOTE, code, where, message, ""); }

    @Override public String toString() {
        String kind = switch (level) { case ERROR -> "冲突"; case WARNING -> "警告"; case NOTE -> "说明"; };
        return kind + " [" + code + "] " + where + "  " + message + (hint.isEmpty() ? "" : "\n      处理办法  " + hint);
    }
}
