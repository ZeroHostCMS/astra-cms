package io.astra.doctype.store;

import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.RetryLaterException;

/**
 * An earlier request with the same idempotency key is still running. A 503, not a 4xx: nothing is wrong with the
 * request, and a client that sends it again after a moment gets its answer.
 */
public class KeyBusyException extends RetryLaterException {

    KeyBusyException() { super(Message.of("doc.idempotency.busy"), 2); }
}
