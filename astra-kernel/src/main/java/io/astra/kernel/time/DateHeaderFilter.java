package io.astra.kernel.time;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.Provider;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * An answer of the API says what time it is on the server ({@code Date}), so that a device can tell how wrong its own clock
 * is. What is refused before it reaches a resource, such as a request without a sign-in or an unknown path, has none.
 */
@Provider
public class DateHeaderFilter implements ContainerResponseFilter {

    /** The format of HTTP. The JDK's RFC 1123 one writes the first nine days of a month with one digit. */
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        response.getHeaders().putSingle(HttpHeaders.DATE, FORMAT.format(Instant.now()));
    }
}
