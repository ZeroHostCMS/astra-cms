package io.astra.spi.app;

import io.astra.spi.i18n.Localized;
import io.astra.spi.i18n.Message;

/**
 * A call into a Tier 1 plugin did not produce a result. {@link #reason()} is one of {@code rejected} (bulkhead full),
 * {@code open} (circuit breaker open), {@code timeout} (deadline passed), {@code denied} (capability refused),
 * {@code refused} (the plugin works and cannot serve this request, which it says with an
 * {@link io.astra.spi.i18n.InvalidArgumentException}), {@code later} (the same, but asking again may succeed, which it says
 * with a {@link io.astra.spi.i18n.RetryLaterException}) or {@code failed} (the plugin threw). Callers keep working without
 * the plugin's answer and report the reason.
 */
public class PluginException extends RuntimeException implements Localized {

    private final String reason;
    private final Message message;

    public PluginException(String reason, String message, Throwable cause) {
        this(reason, Message.text(message), cause);
    }

    public PluginException(String reason, Message message, Throwable cause) {
        super(message.english(), cause);
        this.reason = reason;
        this.message = message;
    }

    public String reason() { return reason; }

    @Override
    public Message localized() { return message; }
}
