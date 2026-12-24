package io.astra.apps.pos;

import io.astra.spi.i18n.Message;

/** A cart that a price book cannot price. A sale that already happened is kept all the same, and flagged. */
class PriceBookException extends RuntimeException {

    private final transient Message reason;

    PriceBookException(Message reason) {
        super(reason.code());
        this.reason = reason;
    }

    Message reason() { return reason; }
}
