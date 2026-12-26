package io.astra.pluginhost.jvm;

import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.RetryLaterException;
import io.astra.spi.integration.CapabilityDeniedException;
import io.astra.spi.integration.PartnerHttp;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * {@link PartnerHttp} for one plugin version: only the origins in its manifest, within its call deadline. A redirect is
 * handed to the plugin and never followed: the headers of a request, credentials among them, would go along to an origin
 * that nobody has checked.
 *
 * <p>A manifest with an {@code http-timeout} below its {@code timeout} gets answers or failures while the call can still say
 * something about them. A request is then not even started unless the call has time to wait for it to the end, so a request
 * that somebody waited for in vain is never mistaken for one that was not sent.
 */
final class GrantedPartnerHttp implements PartnerHttp {

    private static final Logger LOG = Logger.getLogger(GrantedPartnerHttp.class);
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    /** A partner answer larger than this is refused: a plugin runs in the server JVM and must not buffer gigabytes. */
    static final int MAX_BODY_BYTES = 4 * 1024 * 1024;

    private final String identity;
    private final Set<String> granted;
    private final Duration timeout;
    private final boolean shorterThanCall;
    private final Set<String> deniedOnce = ConcurrentHashMap.newKeySet();

    GrantedPartnerHttp(PluginManifest manifest) {
        this.identity = manifest.identity();
        this.granted = Set.copyOf(manifest.network());
        this.timeout = manifest.httpTimeout();
        this.shorterThanCall = timeout.compareTo(manifest.timeout()) < 0;
    }

    @Override
    public Response get(String url) { return get(url, Map.of()); }

    @Override
    public Response get(String url, Map<String, String> headers) {
        return send(url, with(headers, HttpRequest.newBuilder(check(url))).GET());
    }

    @Override
    public Response postJson(String url, String json) { return postJson(url, json, Map.of()); }

    @Override
    public Response postJson(String url, String json, Map<String, String> headers) {
        return send(url, with(headers, HttpRequest.newBuilder(check(url)))
                .setHeader("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    private HttpRequest.Builder with(Map<String, String> headers, HttpRequest.Builder request) {
        headers.forEach((name, value) -> {
            try {
                request.setHeader(name, value);
            } catch (IllegalArgumentException e) {
                // The JDK's sentence repeats the value, which may be a credential.
                throw new UncheckedPartnerException(identity + ": the request header " + name + " cannot be sent", null);
            }
        });
        return request;
    }

    private URI check(String url) {
        String origin;
        try {
            origin = PluginManifest.origin(url);
        } catch (IllegalArgumentException e) {
            throw new CapabilityDeniedException(Message.of("plugin.capability.not-a-url", "plugin", identity, "url", url));
        }
        if (!granted.contains(origin)) {
            String caller = ScopedPluginIdentity.current().orElse(identity);
            // WARN once per origin and plugin version, then DEBUG: a plugin that tries an ungranted host on every call
            // (FastShip 1.1 does, by design of the demo) must not flood the log.
            if (deniedOnce.add(origin)) LOG.warnf("PartnerHttp denied %s for %s (granted: %s); further denials of this origin log at DEBUG", clean(url), caller, granted);
            else LOG.debugf("PartnerHttp denied %s for %s", clean(url), caller);
            throw new CapabilityDeniedException(Message.of("plugin.capability.network-denied", "plugin", caller, "origin", origin, "granted", granted));
        }
        return URI.create(url.trim());
    }

    private static String clean(String text) { return PluginCall.CURRENT.isBound() ? PluginCall.CURRENT.get().clean(text) : text; }

    private Response send(String url, HttpRequest.Builder request) {
        if (shorterThanCall && PluginCall.CURRENT.isBound() && PluginCall.CURRENT.get().left().compareTo(timeout) < 0) throw new NoTimeLeft(identity);
        CompletableFuture<HttpResponse<byte[]>> call = CLIENT.sendAsync(request.timeout(timeout).setHeader("X-Astra-Plugin", identity).build(),
                HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_BODY_BYTES));
        try {
            // For the whole answer: the client's own limit ends with the headers, and a body may arrive drop by drop.
            HttpResponse<byte[]> response = call.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return new Response(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8));
        } catch (ExecutionException e) {
            throw new UncheckedPartnerException(identity + " could not reach " + url + ": " + e.getCause().getMessage(), e.getCause());
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new UncheckedPartnerException(identity + " could not reach " + url + ": no complete answer within " + timeout.toMillis() + " ms", e);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new UncheckedPartnerException(identity + " was interrupted calling " + url, e);
        }
    }

    /** The request was not started, because the call would have ended before its answer. */
    static final class NoTimeLeft extends RetryLaterException {
        NoTimeLeft(String identity) { super(Message.of("plugin.no-time-left", "plugin", identity), 30); }
    }

    /** A network failure; plain RuntimeException so the plugin needs no host type to handle it. */
    static final class UncheckedPartnerException extends RuntimeException {
        UncheckedPartnerException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
