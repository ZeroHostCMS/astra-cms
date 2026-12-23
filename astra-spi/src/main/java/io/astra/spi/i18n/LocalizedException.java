package io.astra.spi.i18n;

/**
 * A request that cannot be honoured, with the HTTP status to answer with and a message the kernel renders in the
 * caller's language. {@link #getMessage()} is the English sentence, for logs.
 */
public class LocalizedException extends RuntimeException implements Localized {

    private final int status;
    private final Message message;

    public LocalizedException(int status, Message message) {
        this(status, message, null);
    }

    public LocalizedException(int status, Message message, Throwable cause) {
        super(message.english(), cause);
        this.status = status;
        this.message = message;
    }

    public int status() { return status; }

    @Override
    public Message localized() { return message; }
}
