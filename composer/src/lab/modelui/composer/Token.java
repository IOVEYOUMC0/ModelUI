package lab.modelui.composer;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** GLSL tokens with their origin. Comments and spliced lines vanish here, line ends stay for the preprocessor. */
record Token(Kind kind, String text, boolean spaced, String file, int line) {
    enum Kind { WORD, NUMBER, MARK, END }

    private static final String[] MARKS = {"<<=", ">>=", "##", "<<", ">>", "<=", ">=", "==", "!=", "&&", "||", "^^", "++", "--",
        "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^="};

    boolean is(String value) { return kind != Kind.END && text.equals(value); }
    boolean word() { return kind == Kind.WORD; }
    String at() { return file + ":" + line; }

    private static final Pattern VERSION = Pattern.compile("(?m)^[ \\t\\uFEFF]*#[ \\t]*version\\b[ \\t]*(\\d{3})?[^\\r\\n]*(\\r\\n|\\n|\\r|$)");

    /** The lines with #version, one in a comment does not count. Group 1 is the number, group 2 the line end. */
    static Matcher version(String source) { return VERSION.matcher(bare(source)); }

    /** Before GLSL 420 a backslash does not continue a comment. */
    static boolean continues(String source) {
        Matcher m = version(source);
        return m.find() && m.group(1) != null && Integer.parseInt(m.group(1)) >= 420;
    }

    /** The same text with spaces in place of comments and spliced line ends, so that positions stay the same. */
    private static String bare(String source) {
        StringBuilder out = new StringBuilder(source);
        for (int at = 0; at < source.length(); ) {
            int end = at + 1, splice = splice(source, at);
            boolean blank = true;
            if (splice > 0) end = at + splice;
            else if (source.startsWith("//", at)) while (end < source.length() && "\r\n".indexOf(source.charAt(end)) < 0) ++end;
            else if (source.startsWith("/*", at)) end = (end = source.indexOf("*/", at + 2)) < 0 ? source.length() : end + 2;
            else {
                blank = false;
                if (source.charAt(at) == '"') {
                    while (end < source.length() && "\"\r\n".indexOf(source.charAt(end)) < 0) ++end;
                    if (end < source.length() && source.charAt(end) == '"') ++end;
                }
            }
            if (blank) for (int i = at; i < end; ++i) out.setCharAt(i, ' ');
            at = end;
        }
        return out.toString();
    }

    static List<Token> read(String source, String file) { return read(source, file, false); }

    static List<Token> read(String source, String file, boolean continued) {
        List<Token> out = new ArrayList<>();
        int at = 0, line = 1, size = source.length();
        boolean spaced = false;
        while (at < size) {
            char c = source.charAt(at);
            int splice = splice(source, at);
            if (splice > 0) {
                at += splice;
                ++line;
                spaced = true;
            } else if (c == '\n' || c == '\r') {
                at += c == '\r' && at + 1 < size && source.charAt(at + 1) == '\n' ? 2 : 1;
                out.add(new Token(Kind.END, "\n", spaced, file, line++));
                spaced = false;
            } else if (c <= ' ' || c == '\uFEFF') {
                ++at;
                spaced = true;
            } else if (source.startsWith("//", at)) {
                while (at < size && source.charAt(at) != '\n' && source.charAt(at) != '\r') {
                    int jump = continued ? splice(source, at) : 0;
                    if (jump > 0) ++line;
                    at += Math.max(jump, 1);
                }
                spaced = true;
            } else if (source.startsWith("/*", at)) {
                int end = source.indexOf("*/", at + 2);
                if (end < 0) end = size;
                for (int i = at; i < end; ++i) if (source.charAt(i) == '\n') ++line;
                at = Math.min(size, end + 2);
                spaced = true;
            } else {
                int end = at + 1;
                Kind kind = Kind.MARK;
                if (Character.isLetter(c) || c == '_') {
                    kind = Kind.WORD;
                    while (end < size && (Character.isLetterOrDigit(source.charAt(end)) || source.charAt(end) == '_')) ++end;
                } else if (digit(c) || c == '.' && end < size && digit(source.charAt(end))) {
                    kind = Kind.NUMBER;
                    while (end < size && (Character.isLetterOrDigit(source.charAt(end)) || source.charAt(end) == '.'
                            || "+-".indexOf(source.charAt(end)) >= 0 && "eE".indexOf(source.charAt(end - 1)) >= 0 && !source.startsWith("0x", at))) ++end;
                } else if (c == '"') {
                    while (end < size && source.charAt(end) != '"' && source.charAt(end) != '\n') ++end;
                    end = Math.min(size, end + 1);
                } else {
                    for (String mark : MARKS) if (source.startsWith(mark, at)) { end = at + mark.length(); break; }
                }
                out.add(new Token(kind, source.substring(at, end), spaced, file, line));
                spaced = false;
                at = end;
            }
        }
        out.add(new Token(Kind.END, "\n", spaced, file, line));
        return out;
    }

    private static boolean digit(char c) { return c >= '0' && c <= '9'; }

    /** Length of a backslash and the line end after it, 0 without one. */
    private static int splice(String source, int at) {
        if (source.charAt(at) != '\\') return 0;
        if (source.startsWith("\r\n", at + 1)) return 3;
        return at + 1 < source.length() && "\r\n".indexOf(source.charAt(at + 1)) >= 0 ? 2 : 0;
    }
}
