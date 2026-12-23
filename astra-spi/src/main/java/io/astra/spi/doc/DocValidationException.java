package io.astra.spi.doc;

import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;

import java.util.List;

/**
 * Raised by the kernel or a hook when a document violates its DocType or a business rule. Give it {@link Message}s, so
 * the caller reads the problem in their language and clients can match its code; a plain string still works and reaches
 * the caller word for word.
 */
public class DocValidationException extends LocalizedException {

    private final List<Message> messages;

    private DocValidationException(List<Message> messages, Void marker) {
        super(422, messages.size() == 1 ? messages.getFirst() : Message.of("validation.failed", "errors", List.copyOf(messages)));
        this.messages = List.copyOf(messages);
    }

    public DocValidationException(List<String> errors) {
        this(errors.stream().map(Message::text).toList(), null);
    }

    public DocValidationException(String error) {
        this(List.of(Message.text(error)), null);
    }

    public DocValidationException(Message message) {
        this(List.of(message), null);
    }

    /** Several problems reported at once. */
    public static DocValidationException of(List<Message> messages) {
        return new DocValidationException(messages, null);
    }

    /** {@code new DocValidationException(Message.of(code, …))}. */
    public static DocValidationException of(String code, Object... namesAndValues) {
        return new DocValidationException(Message.of(code, namesAndValues));
    }

    /** The problems in English. */
    public List<String> errors() { return messages.stream().map(Message::english).toList(); }

    public List<Message> messages() { return messages; }
}
