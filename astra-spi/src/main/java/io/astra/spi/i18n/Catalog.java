package io.astra.spi.i18n;

import io.astra.spi.money.Money;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The sentences behind message codes, by language: every {@code META-INF/astra/i18n/messages.properties} (English, the
 * reference) and {@code messages_<locale>.properties} on the classpath, in UTF-8. The same code in two modules is a
 * startup error. Immutable, and plain data: it holds no reference to the class loader it was read from.
 *
 * <p>Placeholders are named: {@code field '{field}' is required}. A value is inserted as it is, so apostrophes need no
 * escaping and codes, names and identifiers are not reformatted; {@code {n,number}} and {@code {day,date}} format the
 * value the way the language writes it, and a money value is always written with its currency.
 */
public final class Catalog {

    public static final String PATH = "META-INF/astra/i18n/";

    /** Languages the platform itself speaks. Another one needs its {@code messages_<locale>.properties} and a line here. */
    public static final List<Locale> SYSTEM_LOCALES = List.of(Locale.ENGLISH, Locale.forLanguageTag("vi"));

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)(?:,(number|date))?}");

    private static volatile Catalog installed;

    private final Map<Locale, Map<String, String>> sentences;

    private Catalog(Map<Locale, Map<String, String>> sentences) {
        Map<Locale, Map<String, String>> copy = new HashMap<>();
        sentences.forEach((locale, m) -> copy.put(locale, Collections.unmodifiableMap(new TreeMap<>(m))));
        this.sentences = Map.copyOf(copy);
    }

    /** The catalog of everything on the classpath, read once. */
    public static Catalog installed() {
        Catalog c = installed;
        if (c == null) {
            synchronized (Catalog.class) {
                c = installed;
                if (c == null) installed = c = load(applicationLoader());
            }
        }
        return c;
    }

    /** Reads the catalog again from {@code loader}, for a server that starts more than once in one JVM (dev mode, tests). */
    public static Catalog install(ClassLoader loader) {
        Catalog c = load(loader);
        installed = c;
        return c;
    }

    // The context loader sees every app; a plugin's own loader deliberately does not, so it never fills the shared catalog.
    private static ClassLoader applicationLoader() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return context != null && context.getResource(file(Locale.ENGLISH)) != null ? context : Catalog.class.getClassLoader();
    }

    static Catalog load(ClassLoader loader) {
        Map<Locale, Map<String, String>> all = new HashMap<>();
        try {
            for (Locale locale : SYSTEM_LOCALES) {
                Map<String, String> sentences = all.computeIfAbsent(locale, l -> new HashMap<>());
                Map<String, URL> urls = new TreeMap<>();   // a loader may list one jar twice
                for (URL url : Collections.list(loader.getResources(file(locale)))) urls.putIfAbsent(url.toExternalForm(), url);
                for (URL url : urls.values()) {
                    try (InputStream in = url.openStream()) {
                        read(in).forEach((code, sentence) -> {
                            if (sentences.putIfAbsent(code, sentence) != null) {
                                throw new IllegalStateException("message " + code + " (" + locale + ") is declared twice, again in " + url);
                            }
                        });
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the message catalog", e);
        }
        return new Catalog(all);
    }

    /** A catalog of its own from the files of one plugin: file content by language, as in a jar's {@link #PATH}. */
    public static Catalog of(Map<Locale, byte[]> files) {
        Map<Locale, Map<String, String>> all = new HashMap<>();
        files.forEach((locale, bytes) -> {
            try {
                all.put(locale, read(new java.io.ByteArrayInputStream(bytes)));
            } catch (IOException | IllegalArgumentException e) {
                throw new IllegalArgumentException(file(locale) + " cannot be read: " + e.getMessage(), e);
            }
        });
        return new Catalog(all);
    }

    /** A catalog of its own from sentences by language tag and code: what a script's release carries in its {@code messages}. */
    public static Catalog ofSentences(Map<?, ?> byLocale) {
        Map<Locale, Map<String, String>> all = new HashMap<>();
        byLocale.forEach((tag, sentences) -> {
            Map<String, String> m = new HashMap<>();
            if (sentences instanceof Map<?, ?> s) s.forEach((code, text) -> m.put(String.valueOf(code), String.valueOf(text)));
            all.put(Locale.forLanguageTag(String.valueOf(tag)), m);
        });
        return new Catalog(all);
    }

    /** {@code META-INF/astra/i18n/messages.properties} for English, {@code …/messages_vi.properties} for Vietnamese. */
    public static String file(Locale locale) {
        return PATH + (Locale.ENGLISH.equals(locale) ? "messages.properties" : "messages_" + locale.toLanguageTag() + ".properties");
    }

    private static Map<String, String> read(InputStream in) throws IOException {
        Properties p = new Properties();
        p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        Map<String, String> out = new HashMap<>();
        p.forEach((k, v) -> out.put((String) k, (String) v));
        return out;
    }

    /** The message in every language this catalog has a sentence for it in, as text that no longer needs the catalog. */
    public Translations translations(Message message) {
        Map<Locale, String> texts = new HashMap<>();
        for (Locale locale : SYSTEM_LOCALES) {
            if (sentence(message.code(), locale).isPresent()) texts.put(locale, format(message, locale));
        }
        if (texts.isEmpty()) texts.put(Locale.ENGLISH, format(message, Locale.ENGLISH));   // the code and values: better than nothing
        return new Translations(texts);
    }

    /** Every code that has a sentence in {@code locale}. */
    public Set<String> codes(Locale locale) {
        return sentences.getOrDefault(locale, Map.of()).keySet();
    }

    /** The sentence as written, placeholders included, in {@code locale} exactly (no fallback). */
    public Optional<String> sentence(String code, Locale locale) {
        return Optional.ofNullable(sentences.getOrDefault(locale, Map.of()).get(code));
    }

    /** Names of the values a sentence uses. */
    public static Set<String> placeholders(String sentence) {
        Set<String> out = new TreeSet<>();
        Matcher m = PLACEHOLDER.matcher(sentence);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    /** The message in {@code locale}, else in its language without region, else in English, else its bare code and values. */
    public String format(Message message, Locale locale) {
        String sentence = sentence(message.code(), locale)
                .or(() -> sentence(message.code(), Locale.of(locale.getLanguage())))
                .or(() -> sentence(message.code(), Locale.ENGLISH)).orElse(null);
        if (sentence == null) return message.params().isEmpty() ? message.code() : message.code() + " " + message.params();
        Matcher m = PLACEHOLDER.matcher(sentence);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            Object value = message.params().get(m.group(1));
            m.appendReplacement(out, Matcher.quoteReplacement(value(value, m.group(2), locale)));
        }
        return m.appendTail(out).toString();
    }

    /** 12,34 US$ or $12.34: the amount the way the language writes it, always with its currency. */
    private static String money(Money money, Locale locale) {
        NumberFormat format = NumberFormat.getCurrencyInstance(locale);
        format.setCurrency(money.currency());
        format.setMinimumFractionDigits(money.currency().getDefaultFractionDigits());
        format.setMaximumFractionDigits(money.currency().getDefaultFractionDigits());
        return format.format(money.amount());
    }

    private String value(Object value, String style, Locale locale) {
        if (value instanceof Message nested) return format(nested, locale);
        if (value instanceof Translations t) return t.text(locale);
        if (value instanceof Money money) return money(money, locale);
        if (value instanceof List<?> list && !list.isEmpty() && list.stream().allMatch(Message.class::isInstance)) {
            return list.stream().map(m -> format((Message) m, locale)).collect(Collectors.joining("; "));
        }
        if ("number".equals(style) && value instanceof Number n) return NumberFormat.getInstance(locale).format(n);
        if ("date".equals(style) && value instanceof LocalDate d) {
            return d.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale));
        }
        return String.valueOf(value);
    }
}
