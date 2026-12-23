package io.astra.spi.script;

import io.astra.spi.i18n.Localized;
import io.astra.spi.i18n.Message;

/** A tenant script failed; {@link #reason()} is one of {@code invalid}, {@code trap}, {@code timeout}. */
public class ScriptException extends RuntimeException implements Localized {

    private final String reason;
    private final Message message;

    public ScriptException(String reason, String message, Throwable cause) {
        this(reason, Message.text(message), cause);
    }

    public ScriptException(String reason, Message message, Throwable cause) {
        super(message.english(), cause);
        this.reason = reason;
        this.message = message;
    }

    public String reason() { return reason; }

    @Override
    public Message localized() { return message; }
}
