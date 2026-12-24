package io.astra.doctype.store;

import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;

/**
 * An earlier request with the same idempotency key is still running. A 503, not a 4xx: nothing is wrong with the
 * request, and a client that sends it again after a moment gets its answer.
 */
public class KeyBusyException extends LocalizedException {

    /** Seconds after which it is worth asking again, for {@code Retry-After}. */
    public static final int RETRY_AFTER_SECONDS = 2;

    KeyBusyException() { super(503, Message.of("doc.idempotency.busy")); }
}
