package io.astra.spi.i18n;

/** An {@link IllegalArgumentException} about something the caller sent (a tool argument, an artifact), so it is translated. */
public class InvalidArgumentException extends IllegalArgumentException implements Localized {

    private final Message message;

    public InvalidArgumentException(Message message) {
        this(message, null);
    }

    public InvalidArgumentException(Message message, Throwable cause) {
        super(message.english(), cause);
        this.message = message;
    }

    @Override
    public Message localized() { return message; }
}
