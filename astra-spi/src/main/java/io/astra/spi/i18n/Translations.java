package io.astra.spi.i18n;

import java.util.Locale;
import java.util.Map;

/**
 * One sentence already written out in several languages: how a message leaves a plugin, whose own catalog the host
 * must not keep (two versions of a plugin may word the same code differently, and an unloaded one must be collectable).
 */
public record Translations(Map<Locale, String> texts) {

    public Translations {
        texts = Map.copyOf(texts);
    }

    /** In {@code locale}, else its language without region, else English, else whichever there is. */
    public String text(Locale locale) {
        String t = texts.get(locale);
        if (t == null) t = texts.get(Locale.of(locale.getLanguage()));
        if (t == null) t = texts.get(Locale.ENGLISH);
        return t != null ? t : texts.values().stream().findFirst().orElse("");
    }

    @Override
    public String toString() { return text(Locale.ENGLISH); }
}
