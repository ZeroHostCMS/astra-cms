package io.astra.server;

import io.astra.spi.i18n.Catalog;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every message exists in every language with the same values, and every code the sources use has a sentence. */
class MessageCatalogCompletenessTest {

    private static final Path ROOT = Path.of("..");
    /** A code as the first argument of Message.of, DocValidationException.of and the like. */
    private static final Pattern USED = Pattern.compile("(?:Message|DocValidationException)\\s*\\.of\\(\\s*\"([a-z][a-z0-9.\\-]*)\"([^;]*)");
    private static final Pattern THROWN_TEXT = Pattern.compile("new (?:DocValidationException|LocalizedException|AccessDeniedException"
            + "|IamException|ScimException|CapabilityDeniedException)\\((?:\\d+,\\s*)?\"(?!\\w+\", detail\\))");   // SCIM: a keyword of RFC 7644, then the message

    private static List<Path> under(String suffix) {
        try (Stream<Path> files = Files.walk(ROOT)) {
            return files.filter(p -> p.toString().endsWith(suffix)).filter(p -> p.toString().contains("/src/main/"))
                    .filter(p -> !p.toString().contains("/.claude/") && !p.toString().contains("/node_modules/")).sorted().toList();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static Map<String, String> read(Path file) throws IOException {
        List<String> repeated = new ArrayList<>();
        Properties p = new Properties() {
            @Override public synchronized Object put(Object key, Object value) {
                if (containsKey(key)) repeated.add(key.toString());
                return super.put(key, value);
            }
        };
        p.load(new StringReader(Files.readString(file, StandardCharsets.UTF_8)));
        assertEquals(List.of(), repeated, "codes written twice in " + file);
        Map<String, String> out = new HashMap<>();
        p.forEach((k, v) -> out.put(k.toString(), v.toString()));
        return out;
    }

    /** Sentences of all modules, apps and plugins by language. */
    private static Map<Locale, Map<String, String>> all() throws IOException {
        Map<Locale, Map<String, String>> all = new LinkedHashMap<>();
        for (Locale locale : Catalog.SYSTEM_LOCALES) {
            Map<String, String> sentences = new HashMap<>();
            for (Path file : under("/" + Catalog.file(locale))) sentences.putAll(read(file));
            all.put(locale, sentences);
        }
        return all;
    }

    @Test
    void everyLanguageHasEveryMessageWithTheSameValues() throws IOException {
        List<Path> files = under("/" + Catalog.file(Locale.ENGLISH));
        assertTrue(files.size() >= 10, "found only " + files);
        List<String> problems = new ArrayList<>();
        for (Path english : files) {
            Map<String, String> en = read(english);
            for (Locale locale : Catalog.SYSTEM_LOCALES) {
                Map<String, String> other = read(english.resolveSibling(Path.of(Catalog.file(locale)).getFileName()));
                Set<String> missing = new TreeSet<>(en.keySet());
                missing.removeAll(other.keySet());
                missing.forEach(code -> problems.add(code + " has no sentence in " + locale));
                other.forEach((code, sentence) -> {
                    if (!en.containsKey(code)) problems.add(code + " exists in " + locale + " only");
                    else if (!Catalog.placeholders(en.get(code)).equals(Catalog.placeholders(sentence))) {
                        problems.add(code + " (" + locale + ") uses other values than the English sentence");
                    }
                    if (sentence.isBlank()) problems.add(code + " is empty in " + locale);
                });
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void everyCodeTheSourcesUseHasASentenceAndItsValues() throws IOException {
        Map<String, String> en = all().get(Locale.ENGLISH);
        List<String> problems = new ArrayList<>();
        int used = 0;
        for (Path source : under(".java")) {
            Matcher m = USED.matcher(Files.readString(source));
            while (m.find()) {
                String code = m.group(1);
                used++;
                if (code.endsWith(".")) continue;   // completed at run time; the prefix is all there is to see here
                String sentence = en.get(code);
                if (sentence == null) {
                    problems.add(source + ": " + code + " is not in any catalog");
                    continue;
                }
                for (String value : Catalog.placeholders(sentence)) {
                    if (!m.group(2).contains("\"" + value + "\"")) problems.add(source + ": " + code + " is not given '" + value + "'");
                }
            }
        }
        assertTrue(used > 300, "the pattern found only " + used + " uses");
        assertEquals(List.of(), problems);
    }

    @Test
    void noRefusalIsWrittenAsPlainText() throws IOException {
        List<String> problems = new ArrayList<>();
        for (Path source : under(".java")) {
            Matcher m = THROWN_TEXT.matcher(Files.readString(source));
            while (m.find()) problems.add(source + ": " + m.group());
        }
        assertEquals(List.of(), problems, "give these a code and a sentence in the message catalog");
    }
}
