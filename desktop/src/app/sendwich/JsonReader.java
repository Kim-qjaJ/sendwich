package app.sendwich;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.*;

/** Strict, bounded parser for CLI responses. Keep 64-bit numeric IDs exact. */
final class JsonReader {
    private static final Pattern NUMBER = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][-+]?[0-9]+)?");
    private final String input;
    private int pos;

    private JsonReader(String input) { this.input = input; }

    static Map<?,?> read(String input) throws IOException {
        JsonReader reader = new JsonReader(input);
        Object root = reader.value(0);
        reader.space();
        if (!(root instanceof Map<?,?> map) || reader.pos != input.length()) throw invalid();
        return map;
    }

    private static IOException invalid() { return new IOException("Tailscale 응답을 확인할 수 없습니다."); }

    private void space() {
        while (pos < input.length() && " \r\n\t".indexOf(input.charAt(pos)) >= 0) pos++;
    }

    private boolean take(char c) {
        if (pos == input.length() || input.charAt(pos) != c) return false;
        pos++;
        return true;
    }

    private Object value(int depth) throws IOException {
        space();
        if (depth > 48 || pos == input.length()) throw invalid();
        if (take('{')) {
            Map<String,Object> map = new HashMap<>();
            space();
            if (take('}')) return map;
            do {
                space();
                String key = string();
                space();
                if (map.containsKey(key) || !take(':')) throw invalid();
                map.put(key, value(depth + 1));
                space();
            } while (take(','));
            if (!take('}')) throw invalid();
            return map;
        }
        if (take('[')) {
            List<Object> list = new ArrayList<>();
            space();
            if (take(']')) return list;
            do {
                list.add(value(depth + 1));
                space();
            } while (take(','));
            if (!take(']')) throw invalid();
            return list;
        }
        if (input.charAt(pos) == '"') return string();
        if (input.startsWith("true", pos)) { pos += 4; return true; }
        if (input.startsWith("false", pos)) { pos += 5; return false; }
        if (input.startsWith("null", pos)) { pos += 4; return null; }
        Matcher number = NUMBER.matcher(input).region(pos, input.length());
        if (!number.lookingAt() || number.end() - pos > 64) throw invalid();
        pos = number.end();
        try { return new BigDecimal(number.group()); }
        catch (NumberFormatException e) { throw invalid(); }
    }

    private String string() throws IOException {
        if (!take('"')) throw invalid();
        StringBuilder result = new StringBuilder();
        while (pos < input.length()) {
            char c = input.charAt(pos++);
            if (c == '"') return result.toString();
            if (c < 32) throw invalid();
            if (c == '\\') {
                if (pos == input.length()) throw invalid();
                char esc = input.charAt(pos++);
                if (esc == 'u') {
                    int code = 0;
                    for (int i = 0; i < 4; i++) {
                        if (pos == input.length()) throw invalid();
                        int digit = Character.digit(input.charAt(pos++), 16);
                        if (digit < 0) throw invalid();
                        code = code * 16 + digit;
                    }
                    c = (char) code;
                } else {
                    int index = "\"\\/bfnrt".indexOf(esc);
                    if (index < 0) throw invalid();
                    c = "\"\\/\b\f\n\r\t".charAt(index);
                }
            }
            result.append(c);
        }
        throw invalid();
    }
}
