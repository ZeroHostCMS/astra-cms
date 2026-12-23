package io.astra.spi.i18n;

import java.util.Locale;

/** Renders messages ({@code Catalog::format} is one); inject it where a sentence for the caller is needed outside an exception. */
public interface Messages {

    /** In the language of the current request, or English outside one. */
    default String text(Message message) { return text(message, RequestLocale.locale()); }

    String text(Message message, Locale locale);
}
