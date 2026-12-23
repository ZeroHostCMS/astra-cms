package io.astra.spi.i18n;

/** Something, usually an exception, whose explanation can be told in the caller's language. */
public interface Localized {

    Message localized();
}
