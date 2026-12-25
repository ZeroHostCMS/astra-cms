package io.astra.kernel.i18n;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.i18n.RetryLaterException;
import io.astra.spi.money.Money;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The one JSON shape of an error: {@code error} is the sentence in the caller's language, {@code code} and
 * {@code params} are the same in every language. A rejected document keeps {@code error: "validation"} and the
 * sentences in {@code errors}, and adds {@code details} with the code and field of each.
 */
@ApplicationScoped
public class ErrorBody {

    @Inject Messages messages;

    public Response response(int status, Message message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON_TYPE).entity(of(message)).build();
    }

    public Response response(LocalizedException e) {
        if (e instanceof RetryLaterException later) {
            return Response.fromResponse(response(e.status(), e.localized())).header(HttpHeaders.RETRY_AFTER, later.afterSeconds()).build();
        }
        if (!(e instanceof DocValidationException invalid)) return response(e.status(), e.localized());
        return Response.status(e.status()).type(MediaType.APPLICATION_JSON_TYPE).entity(validation(invalid.messages())).build();
    }

    public Map<String, Object> of(Message message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", messages.text(message));
        body.put("code", message.code());
        body.put("params", plain(message.params()));
        return body;
    }

    private Map<String, Object> validation(List<Message> problems) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "validation");
        body.put("code", "validation.failed");
        body.put("errors", problems.stream().map(messages::text).toList());
        body.put("details", problems.stream().map(this::detail).toList());
        return body;
    }

    private Map<String, Object> detail(Message m) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("code", m.code());
        if (m.field() != null) d.put("field", m.field());
        d.put("message", messages.text(m));
        return d;
    }

    /** Values as JSON scalars and lists: whatever a message was given, the body never exposes an object's internals. */
    private Object plain(Object value) {
        return switch (value) {
            case null -> null;
            case Number n -> n;
            case Boolean b -> b;
            case Money m -> Map.of("amount", m.amount(), "currency", m.currency().getCurrencyCode());
            case Message m -> Map.of("code", m.code(), "params", plain(m.params()));   // params are the same in every language
            case Collection<?> c -> c.stream().map(this::plain).toList();
            case Map<?, ?> m -> {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), plain(v)));
                yield out;
            }
            default -> value.toString();
        };
    }
}
