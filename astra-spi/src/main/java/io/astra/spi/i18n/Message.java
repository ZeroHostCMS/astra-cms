package io.astra.spi.i18n;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Something to tell the caller: a stable {@code code} and the values that go into its sentence. The sentence itself
 * lives in the message catalog ({@code META-INF/astra/i18n/messages.properties} and {@code messages_<locale>.properties}
 * of the module or app), so one error reads in the caller's language while clients keep matching on the code.
 *
 * <p>Codes are {@code <module>.<subject>.<problem>} in lower case and are a public contract: they do not change once
 * released. A parameter may itself be a message (the reason inside a longer sentence); it is translated with it.
 */
public record Message(String code, Map<String, Object> params) {

    /** Code of a sentence that has no code of its own; it reaches the caller word for word in every language. */
    public static final String CUSTOM = "validation.custom";

    public Message {
        if (code == null || code.isBlank()) throw new IllegalArgumentException("message code is required");
        params = params == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(params));
    }

    /** {@code Message.of("doctype.field.required", "field", name)}: parameters as name, value, name, value… */
    public static Message of(String code, Object... namesAndValues) {
        if (namesAndValues.length % 2 != 0) throw new IllegalArgumentException("parameters of " + code + " must be name, value pairs");
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) params.put((String) namesAndValues[i], namesAndValues[i + 1]);
        return new Message(code, params);
    }

    /** A free-text sentence, passed on untranslated. */
    public static Message text(String sentence) {
        return of(CUSTOM, "text", sentence == null ? "" : sentence);
    }

    /** What an exception has to say: its own message when it carries one, else its text untranslated. */
    public static Message of(Throwable e) {
        return e instanceof Localized l ? l.localized() : text(String.valueOf(e.getMessage()));
    }

    /** The document field the message is about, when it names one in the parameter {@code field}; else null. */
    public String field() {
        return params.get("field") instanceof String s ? s : null;
    }

    /** The English sentence, for logs and for callers that did not ask for another language. */
    public String english() {
        return Catalog.installed().format(this, Locale.ENGLISH);
    }
}
