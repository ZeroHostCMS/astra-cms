package io.astra.pluginhost.jvm;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Hides values in texts, also in the forms that a request or an answer commonly gives them: escaped in JSON or in a URL, and in
 * Base64, alone or as a part of what was encoded, as in an {@code Authorization: Basic} header. This is for what is printed by
 * mistake. A plugin that wants to give a value away can always write it so that nobody recognises it.
 */
final class Secrets {

    static final Secrets NONE = new Secrets(List.of());

    private static final String HIDDEN = "***";

    private final List<String> written;
    private final List<String> encoded;

    Secrets(List<String> values) {
        Set<String> written = new LinkedHashSet<>();
        Set<String> encoded = new LinkedHashSet<>();
        for (String value : values) {
            written.add(value);
            String json = json(value);
            written.add(json);
            written.add(json.replace("/", "\\/"));
            written.add(ascii(json));
            String url = URLEncoder.encode(value, StandardCharsets.UTF_8);
            for (String form : List.of(url, url.replace("+", "%20"))) {
                written.add(form);
                written.add(lowerHex(form));
            }
            for (int before = 0; before < 3; before++) {
                String core = base64(value, before);
                encoded.add(core);
                encoded.add(core.replace('+', '-').replace('/', '_'));
            }
        }
        this.written = longestFirst(written);
        this.encoded = longestFirst(encoded);
    }

    boolean isEmpty() { return written.isEmpty(); }

    String hide(String text) {
        for (String form : written) text = text.replace(form, HIDDEN);
        for (String core : encoded) text = hideRun(text, core);
        return text;
    }

    private static List<String> longestFirst(Set<String> forms) { return forms.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList(); }

    private static String json(String value) {
        StringBuilder out = new StringBuilder();
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c < ' ' ? unicode(c) : String.valueOf(c));
            }
        }
        return out.toString();
    }

    private static String ascii(String json) {
        StringBuilder out = new StringBuilder();
        for (char c : json.toCharArray()) out.append(c > '~' ? unicode(c) : String.valueOf(c));
        return out.toString();
    }

    private static String unicode(char c) { return "\\u%04x".formatted((int) c); }

    private static String lowerHex(String url) {
        StringBuilder out = new StringBuilder(url);
        for (int i = url.indexOf('%'); i >= 0; i = url.indexOf('%', i + 3)) out.replace(i, i + 3, url.substring(i, i + 3).toLowerCase(Locale.ROOT));
        return out.toString();
    }

    /**
     * The characters that a value always has in Base64 when {@code before} more bytes than a multiple of three stand before it.
     * The ones at its ends are left out where they also depend on its neighbours.
     */
    private static String base64(String value, int before) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        byte[] shifted = new byte[before + bytes.length];
        System.arraycopy(bytes, 0, shifted, before, bytes.length);
        String all = Base64.getEncoder().withoutPadding().encodeToString(shifted);
        return all.substring((before * 8 + 5) / 6, shifted.length * 8 / 6);
    }

    /** With all of the encoded text around it: that says who the value belongs to and has the rest of it. */
    private static String hideRun(String text, String core) {
        int at = text.indexOf(core);
        if (at < 0) return text;
        StringBuilder out = new StringBuilder();
        int done = 0;
        while (at >= 0) {
            int from = at;
            while (from > done && isBase64(text.charAt(from - 1))) from--;
            int to = at + core.length();
            while (to < text.length() && (isBase64(text.charAt(to)) || text.charAt(to) == '=')) to++;
            out.append(text, done, from).append(HIDDEN);
            done = to;
            at = text.indexOf(core, done);
        }
        return out.append(text, done, text.length()).toString();
    }

    private static boolean isBase64(char c) { return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || "+/-_".indexOf(c) >= 0; }
}
