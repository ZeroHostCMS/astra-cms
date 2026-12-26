package io.astra.spi.i18n;

/**
 * Nothing is wrong with the request, but it could not be carried out at this moment: a 503 with {@code Retry-After}, so
 * that a client sends the same request again, which it would not do after a 4xx. Thrown from a lifecycle hook, it rolls
 * everything back. Only for what another attempt can solve; a client may repeat without end.
 */
public class RetryLaterException extends LocalizedException {

    private final int afterSeconds;

    /** @param afterSeconds how long the client should wait at least */
    public RetryLaterException(Message message, int afterSeconds) {
        super(503, message);
        this.afterSeconds = afterSeconds;
    }

    public int afterSeconds() { return afterSeconds; }
}
