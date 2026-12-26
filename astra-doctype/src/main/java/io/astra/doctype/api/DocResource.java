package io.astra.doctype.api;

import io.astra.doctype.permission.DocPermissions;
import io.astra.doctype.permission.DocPermissions.Action;
import io.astra.doctype.privacy.PiiMasking;
import io.astra.doctype.store.DocumentStore;
import io.astra.kernel.tenant.TenantRequest;
import io.astra.kernel.tenant.TenantScope;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Generated document API: one resource serves every DocType.
 * Each handler checks the DocType's permission rules against the caller's roles in the tenant,
 * then runs on a virtual thread with the request's tenant bound in the ScopedValue scope.
 * To a caller who may read only their own documents, another person's answers like a name that does not exist,
 * whatever the action.
 * An AI agent with an account of its own sees personal fields masked, as in the MCP tools, and cannot search by them.
 */
@Path("/api/doc/{doctype}")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RunOnVirtualThread
public class DocResource {

    @Inject DocumentStore store;
    @Inject TenantRequest tenant;
    @Inject DocPermissions permissions;
    @Inject TenantScope scope;
    @Inject DocView view;
    @Inject Caller caller;
    @Inject PiiMasking pii;

    /** Value of the query parameter {@code locale} that asks for every language. */
    private static final String ALL = "all";

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String IDEMPOTENT_REPLAY = "Idempotent-Replay";

    /**
     * Lists documents, newest first; every query parameter other than {@code limit}, {@code offset},
     * {@code after} and {@code locale=all} is a filter on a field or {@code docstatus}. Filters compare with the text
     * in the tenant's default language, whatever language the answer is in. When more documents follow, the
     * {@code X-Next-Cursor} response header carries the value to pass as {@code after} for the next page,
     * which stays fast at any depth (prefer it to {@code offset} beyond the first pages).
     */
    @GET
    public Response list(@PathParam("doctype") String doctype,
                         @QueryParam("limit") @DefaultValue("20") int limit,
                         @QueryParam("offset") @DefaultValue("0") int offset,
                         @QueryParam("after") String after,
                         @Context UriInfo uri) {
        Optional<String> onlyOwner = permissions.requireReadOwner(doctype, tenant.roles(), tenant.userId());
        Map<String, String> filters = new LinkedHashMap<>();
        uri.getQueryParameters().forEach((k, v) -> {
            if (!k.equals("limit") && !k.equals("offset") && !k.equals("after") && !v.isEmpty()) filters.put(k, v.getFirst());
        });
        boolean all = filters.remove("locale", ALL);
        return scoped(() -> {
            if (caller.isAgent()) pii.requireNoPersonalFilter(doctype, filters.keySet());
            DocumentStore.Page page = store.page(doctype, filters, Math.clamp(limit, 1, 200), Math.max(offset, 0), after, onlyOwner);
            Response.ResponseBuilder ok = Response.ok(page.docs().stream().map(d -> toJson(d, all)).toList());
            if (page.next() != null) ok.header("X-Next-Cursor", page.next());
            return ok.build();
        });
    }

    /** Translatable fields are in the caller's language; {@code ?locale=all} adds every language under {@code translations}. */
    @GET
    @Path("/{name}")
    public Map<String, Object> get(@PathParam("doctype") String doctype, @PathParam("name") String name,
                                   @QueryParam("locale") String locale) {
        permissions.requireReadOwner(doctype, tenant.roles(), tenant.userId());
        return scoped(() -> visible(doctype, name).map(d -> toJson(d, ALL.equals(locale)))
                .orElseThrow(() -> notFound(doctype, name)));
    }

    /**
     * Translatable fields of the body are in the request's {@code Content-Language} (the tenant's default without one);
     * a {@code translations} object, language → field → text, writes several languages at once.
     *
     * <p>{@code ?submit=true} also submits the document, in the same transaction and under the same checks as the
     * separate request. With an {@code Idempotency-Key}, a repeated request answers 200 and {@code Idempotent-Replay: true}
     * with the document that the first one made, as it is now; the same key with another request is a 409, and a
     * repeat whose first request does not finish in time is a 503 with {@code Retry-After}. The answer to
     * a repeat is a read, so a caller without read permission cannot send a key at all: refusing them before the key is
     * looked up is the only answer that does not depend on whether it was used.
     */
    @POST
    public Response create(@PathParam("doctype") String doctype, @HeaderParam(HttpHeaders.CONTENT_LANGUAGE) String language,
                           @QueryParam("submit") String submit, @Context HttpHeaders headers, Map<String, Object> body) {
        permissions.require(doctype, tenant.roles(), Action.CREATE);
        return scoped(() -> {
            boolean submitted = submitted(submit);
            if (submitted) {
                store.requireSubmittableOnCreate(doctype);
                permissions.require(doctype, tenant.roles(), Action.SUBMIT);
            }
            String key = idempotencyKey(headers);
            if (key != null) permissions.requireReadOwner(doctype, tenant.roles(), tenant.userId());
            DocumentStore.Created result = store.create(doctype, body, tenant.userId(), language, submitted, key, d -> !hidden(d));
            if (!result.replay()) return created(result.document());
            return Response.ok(toJson(result.document())).header(IDEMPOTENT_REPLAY, true).build();
        });
    }

    /** Refuses anything but true and false: a client that writes {@code submit=1} must not be left with a draft. An empty value counts as none. */
    private static boolean submitted(String parameter) {
        return switch (parameter) {
            case null -> false;
            case "true" -> true;
            case "false" -> false;
            default -> throw DocValidationException.of("doc.submit.parameter");
        };
    }

    private static String idempotencyKey(HttpHeaders headers) {
        List<String> keys = headers.getRequestHeader(IDEMPOTENCY_KEY);
        if (keys == null || keys.isEmpty()) return null;
        if (keys.size() > 1) throw DocValidationException.of("doc.idempotency.key-repeated");
        return keys.getFirst();
    }

    /**
     * Changes the fields in the body. {@code If-Match} names the {@code version} the caller read, and the update is
     * refused when somebody has saved since. Send it with a Table field: its rows replace the stored ones, those
     * another person added included.
     */
    @PUT
    @Path("/{name}")
    public Map<String, Object> update(@PathParam("doctype") String doctype, @PathParam("name") String name,
                                      @HeaderParam(HttpHeaders.CONTENT_LANGUAGE) String language,
                                      @HeaderParam(HttpHeaders.IF_MATCH) String read,
                                      Map<String, Object> patch) {
        // The permission check (if-owner rules need the stored document) runs inside the update's transaction.
        Map<String, Object> changes = patch == null ? null : new LinkedHashMap<>(patch);
        return scoped(() -> store.update(doctype, name, changes, language,
                        existing -> {
                            if (hidden(existing)) throw notFound(doctype, name);
                            permissions.requireWrite(doctype, tenant.roles(), tenant.userId(), existing);
                            requireVersion(existing, read);
                            if (caller.isAgent() && changes != null) pii.dropMasked(existing, changes);
                        })
                .map(this::toJson)
                .orElseThrow(() -> notFound(doctype, name)));
    }

    private static void requireVersion(Document existing, String read) {
        if (read == null || read.isBlank() || read.trim().equals("*")) return;
        if (!read.trim().replace("\"", "").equals(String.valueOf(existing.version()))) {
            throw DocValidationException.of("doc.concurrent-modification", "doctype", existing.doctype(), "name", existing.name());
        }
    }

    @POST
    @Path("/{name}/submit")
    public Map<String, Object> submit(@PathParam("doctype") String doctype, @PathParam("name") String name) {
        return scoped(() -> {
            store.requireSubmittable(doctype);
            Document existing = visible(doctype, name).orElseThrow(() -> notFound(doctype, name));
            permissions.requireSubmit(doctype, tenant.roles(), tenant.userId(), existing);
            return store.submit(doctype, name).map(this::toJson)
                    .orElseThrow(() -> notFound(doctype, name));
        });
    }

    @POST
    @Path("/{name}/cancel")
    public Map<String, Object> cancel(@PathParam("doctype") String doctype, @PathParam("name") String name) {
        permissions.require(doctype, tenant.roles(), Action.CANCEL);
        return scoped(() -> {
            store.requireSubmittable(doctype);
            visible(doctype, name).orElseThrow(() -> notFound(doctype, name));
            return store.cancel(doctype, name).map(this::toJson)
                    .orElseThrow(() -> notFound(doctype, name));
        });
    }

    @POST
    @Path("/{name}/amend")
    public Response amend(@PathParam("doctype") String doctype, @PathParam("name") String name) {
        permissions.require(doctype, tenant.roles(), Action.CREATE);
        return scoped(() -> {
            store.requireSubmittable(doctype);
            visible(doctype, name).orElseThrow(() -> notFound(doctype, name));
            return created(store.amend(doctype, name, tenant.userId()).orElseThrow(() -> notFound(doctype, name)));
        });
    }

    /** The document, unless the caller must not learn that it exists. A document never changes owner. */
    private Optional<Document> visible(String doctype, String name) {
        return store.get(doctype, name).filter(d -> !hidden(d));
    }

    private boolean hidden(Document d) {
        return permissions.hides(d.doctype(), tenant.roles(), tenant.userId(), d);
    }

    private Response created(Document d) {
        return Response.created(URI.create("/api/doc/" + segment(d.doctype()) + "/" + segment(d.name()))).entity(toJson(d)).build();
    }

    /** Everything that means something in a path is escaped, the semicolon too: what follows one is not part of the name. */
    private static String segment(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20"); }

    private static LocalizedException notFound(String doctype, String name) {
        return new LocalizedException(404, Message.of("doc.not-found", "doctype", doctype, "name", name));
    }

    /** Binds the request's tenant, language and display zone for the duration of the kernel call. */
    private <T> T scoped(ScopedValue.CallableOp<T, RuntimeException> work) {
        return scope.call(work);
    }

    private Map<String, Object> toJson(Document d) { return toJson(d, false); }

    private Map<String, Object> toJson(Document d, boolean allLanguages) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("doctype", d.doctype());
        m.put("name", d.name());
        m.put("docstatus", d.docstatus());
        m.put("owner", d.owner());
        m.put("createdAt", DocView.time(d.createdAt()));
        m.put("modifiedAt", DocView.time(d.modifiedAt()));
        m.put("version", d.version());
        m.put("amendedFrom", d.amendedFrom());
        m.put("data", view.data(d));
        if (allLanguages) m.put("translations", view.translations(d));
        return caller.isAgent() ? pii.maskDocument(m) : m;
    }
}
