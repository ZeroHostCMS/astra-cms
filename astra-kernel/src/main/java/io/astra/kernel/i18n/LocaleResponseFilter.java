package io.astra.kernel.i18n;

import io.astra.kernel.tenant.TenantRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.Provider;

/** Says which language was answered, and tells caches that the answer depends on the language and time zone asked for. */
@Provider
public class LocaleResponseFilter implements ContainerResponseFilter {

    @Inject TenantRequest request;

    @Override
    public void filter(ContainerRequestContext req, ContainerResponseContext res) {
        if (request.locale() != null) res.getHeaders().putSingle(HttpHeaders.CONTENT_LANGUAGE, request.locale().toLanguageTag());
        res.getHeaders().add(HttpHeaders.VARY, HttpHeaders.ACCEPT_LANGUAGE + ", " + LocaleResolverFilter.TIME_ZONE_HEADER);
    }
}
