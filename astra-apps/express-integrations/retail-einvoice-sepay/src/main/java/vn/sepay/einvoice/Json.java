package vn.sepay.einvoice;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** As much JSON as this plugin needs: a Tier 1 plugin sees the JDK and the SPI, and no library. */
final class Json {

    private static final int DEEPEST = 50;

    private final String text;
    private int at;

    private Json(String text) { this.text = text; }

    /** Name, value, name, value; the order stays, and a value that is null is left out. */
    static Map<String, Object> object(Object... namesAndValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) if (namesAndValues[i + 1] != null) out.put((String) namesAndValues[i], namesAndValues[i + 1]);
        return out;
    }

    static String write(Object value) {
        return switch (value) {
            case null -> "null";
            case Map<?, ?> fields -> fields.entrySet().stream().map(e -> write(e.getKey()) + ":" + write(e.getValue())).collect(Collectors.joining(",", "{", "}"));
            case List<?> values -> values.stream().map(Json::write).collect(Collectors.joining(",", "[", "]"));
            case BigDecimal number -> number.toPlainString();
            case Number number -> number.toString();
            case Boolean yes -> yes.toString();
            default -> quoted(value.toString());
        };
    }

    private static String quoted(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < ' ') out.append("\\u%04x".formatted((int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    /** Maps, lists, strings, {@link BigDecimal}s, booleans and nulls. @throws IllegalArgumentException when it is no JSON */
    static Object read(String text) {
        Json json = new Json(text);
        Object value = json.value(0);
        json.space();
        if (json.at < text.length()) throw json.wrong();
        return value;
    }

    /** The value at a path of field names; null when a part of it is missing. */
    static Object at(Object json, String... path) {
        Object here = json;
        for (String name : path) here = here instanceof Map<?, ?> fields ? fields.get(name) : null;
        return here;
    }

    /** As text, whether it was sent as a string or as a number; null when it is missing or blank. */
    static String text(Object json, String... path) {
        Object value = at(json, path);
        if (value == null || value instanceof Map || value instanceof List) return null;
        String s = value instanceof BigDecimal n ? n.toPlainString() : value.toString();
        return s.isBlank() ? null : s.strip();
    }

    static List<?> list(Object json, String... path) { return at(json, path) instanceof List<?> values ? values : List.of(); }

    private Object value(int depth) {
        if (depth > DEEPEST) throw wrong();
        space();
        return switch (peek()) {
            case '{' -> fields(depth);
            case '[' -> values(depth);
            case '"' -> string();
            case 't' -> word("true", true);
            case 'f' -> word("false", false);
            case 'n' -> word("null", null);
            default -> number();
        };
    }

    private Map<String, Object> fields(int depth) {
        Map<String, Object> out = new LinkedHashMap<>();
        at++;
        space();
        if (peek() == '}') { at++; return out; }
        while (true) {
            space();
            if (peek() != '"') throw wrong();
            String name = string();
            space();
            expect(':');
            out.put(name, value(depth + 1));
            space();
            if (peek() == '}') { at++; return out; }
            expect(',');
        }
    }

    private List<Object> values(int depth) {
        List<Object> out = new ArrayList<>();
        at++;
        space();
        if (peek() == ']') { at++; return out; }
        while (true) {
            out.add(value(depth + 1));
            space();
            if (peek() == ']') { at++; return out; }
            expect(',');
        }
    }

    private String string() {
        StringBuilder out = new StringBuilder();
        at++;
        while (peek() != '"') {
            char c = text.charAt(at++);
            if (c != '\\') { out.append(c); continue; }
            char escaped = peek();
            at++;
            switch (escaped) {
                case 'n' -> out.append('\n');
                case 't' -> out.append('\t');
                case 'r' -> out.append('\r');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'u' -> {
                    if (at + 4 > text.length()) throw wrong();
                    out.append((char) Integer.parseInt(text, at, at + 4, 16));
                    at += 4;
                }
                default -> out.append(escaped);
            }
        }
        at++;
        return out.toString();
    }

    private BigDecimal number() {
        int from = at;
        while (at < text.length() && "+-0123456789.eE".indexOf(text.charAt(at)) >= 0) at++;
        if (at == from || at - from > 40) throw wrong();
        return new BigDecimal(text.substring(from, at));
    }

    private Object word(String word, Object value) {
        if (!text.startsWith(word, at)) throw wrong();
        at += word.length();
        return value;
    }

    private void space() { while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++; }

    private char peek() {
        if (at >= text.length()) throw wrong();
        return text.charAt(at);
    }

    private void expect(char c) {
        if (peek() != c) throw wrong();
        at++;
    }

    private IllegalArgumentException wrong() { return new IllegalArgumentException("no JSON at character " + at); }
}
