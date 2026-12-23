package io.astra.doctype.api;

import io.astra.doctype.permission.DocPermissions.AccessDeniedException;
import io.astra.doctype.registry.DocTypeOverlays;
import io.astra.kernel.tenant.TenantRequest;
import io.astra.kernel.tenant.TenantScope;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;

/**
 * Per-tenant DocType overlays. Every member may read them (they shape the forms they use); only the
 * tenant's {@code admin} role may change them. Bodies are YAML ({@code application/yaml} or text).
 */
@Path("/api/overlay")
@Produces(MediaType.APPLICATION_JSON)
@RunOnVirtualThread
public class OverlayResource {

    static final String ADMIN_ROLE = "admin";

    @Inject DocTypeOverlays overlays;
    @Inject TenantRequest tenant;
    @Inject TenantScope scope;

    @GET
    public List<String> list() {
        return scoped(() -> overlays.overlaid());
    }

    @GET
    @Path("/{doctype}")
    public Map<String, Object> get(@PathParam("doctype") String doctype) {
        return scoped(() -> overlays.get(doctype).orElseThrow(() -> noOverlay(doctype)));
    }

    @PUT
    @Path("/{doctype}")
    @Consumes({"application/yaml", "text/yaml", MediaType.TEXT_PLAIN})
    public Map<String, Object> put(@PathParam("doctype") String doctype, String yaml) {
        requireAdmin(Message.of("permission.overlay.change", "doctype", doctype));
        return scoped(() -> overlays.put(doctype, yaml, tenant.userId()));
    }

    @DELETE
    @Path("/{doctype}")
    public Response delete(@PathParam("doctype") String doctype) {
        requireAdmin(Message.of("permission.overlay.remove", "doctype", doctype));
        if (!scoped(() -> overlays.delete(doctype))) throw noOverlay(doctype);
        return Response.noContent().build();
    }

    private static LocalizedException noOverlay(String doctype) {
        return new LocalizedException(404, Message.of("overlay.not-found", "doctype", doctype));
    }

    private void requireAdmin(Message denied) {
        if (!tenant.roles().contains(ADMIN_ROLE)) throw new AccessDeniedException(denied);
    }

    private <T> T scoped(ScopedValue.CallableOp<T, RuntimeException> work) {
        return scope.call(work);
    }
}
