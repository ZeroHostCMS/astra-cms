package io.astra.spi.integration;

import io.astra.spi.i18n.Localized;
import io.astra.spi.i18n.Message;

/** A plugin asked for something its manifest does not grant, for example a host outside {@code capabilities.network}. */
public class CapabilityDeniedException extends RuntimeException implements Localized {

    private final Message message;

    public CapabilityDeniedException(String message) {
        this(Message.text(message));
    }

    public CapabilityDeniedException(Message message) {
        super(message.english());
        this.message = message;
    }

    @Override
    public Message localized() { return message; }
}
