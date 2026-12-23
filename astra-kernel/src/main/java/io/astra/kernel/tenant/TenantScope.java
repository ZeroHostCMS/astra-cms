package io.astra.kernel.tenant;

import io.astra.spi.i18n.RequestLocale;
import io.astra.spi.tenant.TenantContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Runs a resource's work in the scope of the current request: its tenant ({@link TenantContext}), its language and its
 * display time zone ({@link RequestLocale}), all taken from what the request filters verified.
 */
@ApplicationScoped
public class TenantScope {

    @Inject TenantRequest request;

    public <T, X extends Throwable> T call(ScopedValue.CallableOp<T, X> work) throws X {
        return TenantContext.call(request.tenantId(), () -> RequestLocale.call(request.locale(), request.displayZone(), work));
    }
}
