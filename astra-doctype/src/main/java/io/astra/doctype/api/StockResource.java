package io.astra.doctype.api;

import io.astra.doctype.permission.DocPermissions;
import io.astra.doctype.permission.DocPermissions.Action;
import io.astra.doctype.stock.StockLedgerStore;
import io.astra.kernel.tenant.TenantRequest;
import io.astra.kernel.tenant.TenantScope;
import io.astra.spi.i18n.RequestLocale;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

/**
 * Read access to the tenant's stock ledger. Whoever may read every warehouse may read it. Items are the wrong key:
 * cashiers read those, and the ledger says what each one costs.
 */
@Path("/api/stock")
@Produces(MediaType.APPLICATION_JSON)
@RunOnVirtualThread
public class StockResource {

    @Inject StockLedgerStore stock;
    @Inject DocPermissions permissions;
    @Inject TenantRequest tenant;
    @Inject TenantScope scope;

    @ConfigProperty(name = "astra.stock.warehouse-doctype", defaultValue = "Warehouse")
    String warehouseDoctype;

    /**
     * Balances by warehouse and item. When more follow, the {@code X-Next-Cursor} response header carries the value to pass
     * as {@code after} for the next page.
     */
    @GET
    @Path("/balances")
    public Response balances(@QueryParam("warehouse") String warehouse, @QueryParam("item") String item,
                             @QueryParam("after") String after, @QueryParam("limit") @DefaultValue("50") int limit) {
        return scoped(() -> {
            StockLedgerStore.BalancePage page = stock.balancePage(warehouse, item, after, Math.clamp(limit, 1, 500));
            Response.ResponseBuilder ok = Response.ok(page.rows());
            if (page.next() != null) ok.header("X-Next-Cursor", page.next());
            return ok.build();
        });
    }

    @GET
    @Path("/entries")
    public List<Map<String, Object>> entries(@QueryParam("voucher_no") String voucherNo, @QueryParam("item") String item,
                                             @QueryParam("warehouse") String warehouse, @QueryParam("limit") @DefaultValue("50") int limit) {
        return scoped(() -> {
            List<Map<String, Object>> entries = stock.entries(voucherNo, item, warehouse, Math.clamp(limit, 1, 500));
            // posted_at is a moment, shown in the zone the caller asked for; posting_date is the business date and stays.
            if (RequestLocale.displayZone().isPresent()) {
                entries.forEach(e -> e.computeIfPresent("posted_at", (k, at) -> DocView.time(((Timestamp) at).toInstant())));
            }
            return entries;
        });
    }

    private <T> T scoped(ScopedValue.CallableOp<T, RuntimeException> work) {
        permissions.require(warehouseDoctype, tenant.roles(), Action.READ);
        return scope.call(work);
    }
}
