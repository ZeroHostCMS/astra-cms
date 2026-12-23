package io.astra.kernel.i18n;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Chooses a language from an {@code Accept-Language} header (RFC 9110, lookup matching of RFC 4647). */
public final class LocaleNegotiation {

    private LocaleNegotiation() { }

    /** The best of {@code offered} for the header: {@code vi-VN} finds {@code vi}. Empty for no header, no match or a malformed one. */
    public static Optional<Locale> best(String acceptLanguage, List<Locale> offered) {
        if (acceptLanguage == null || acceptLanguage.isBlank()) return Optional.empty();
        try {
            List<Locale.LanguageRange> wanted = Locale.LanguageRange.parse(acceptLanguage).stream()
                    .filter(r -> r.getWeight() > 0).toList();   // q=0 means "not this one"
            return Optional.ofNullable(Locale.lookup(wanted, offered));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();   // a language is a preference: a bad header never fails a request
        }
    }
}
