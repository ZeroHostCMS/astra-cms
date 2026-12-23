package io.astra.kernel.i18n;

import io.astra.kernel.tenant.TenantRequest;
import io.astra.spi.i18n.Catalog;
import io.astra.spi.i18n.Message;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.tenant.TenantProfile;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.Provider;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Locale;

/**
 * Settles the language and display time zone of a request, in two steps. This filter runs before the tenant is known
 * and negotiates among the languages the platform speaks, so a refusal to resolve the tenant is already translated;
 * {@link OfTenant} runs after and negotiates again among the languages the tenant offers, falling back to its default.
 */
@Provider
@Priority(Priorities.USER - 100)
public class LocaleResolverFilter implements ContainerRequestFilter {

    /** IANA zone in which date-times of the response are shown; it never changes a business date. */
    public static final String TIME_ZONE_HEADER = "X-Astra-Timezone";

    @Inject TenantRequest request;
    @Inject ErrorBody errors;

    @Override
    public void filter(ContainerRequestContext ctx) {
        request.locale(LocaleNegotiation.best(ctx.getHeaderString(HttpHeaders.ACCEPT_LANGUAGE), Catalog.SYSTEM_LOCALES).orElse(Locale.ENGLISH));
        String zone = ctx.getHeaderString(TIME_ZONE_HEADER);
        if (zone == null || zone.isBlank()) return;
        try {
            request.displayZone(ZoneId.of(zone.trim()));
        } catch (DateTimeException e) {
            ctx.abortWith(errors.response(400, Message.of("request.timezone.invalid", "header", TIME_ZONE_HEADER, "zone", zone.trim())));
        }
    }

    /** The second step, once {@code TenantResolverFilter} has resolved the tenant. */
    @Provider
    @Priority(Priorities.USER + 100)
    public static class OfTenant implements ContainerRequestFilter {

        @Inject TenantRequest request;
        @Inject Instance<TenantProfile> profile;

        @Override
        public void filter(ContainerRequestContext ctx) {
            if (request.tenantId() == null || !profile.isResolvable()) return;
            String wanted = ctx.getHeaderString(HttpHeaders.ACCEPT_LANGUAGE);
            TenantContext.run(request.tenantId(), () -> request.locale(LocaleNegotiation.best(wanted, profile.get().locales())
                    .orElseGet(() -> profile.get().defaultLocale())));
        }
    }
}
