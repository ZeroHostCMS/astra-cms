package vn.sepay.einvoice;

import io.astra.spi.integration.PartnerHttp;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** SePay as its documentation describes it, in memory: tokens, requests that are worked on later, references that are taken once. */
final class SepayStandIn extends Clock implements PartnerHttp {

    static final String SECRET = "s3cret-of-the-shop";

    Instant now = Instant.parse("2026-12-25T03:00:00Z");
    /** Method, path and body of every call but those for a token. */
    final List<String> calls = new ArrayList<>();
    final List<Object> sent = new ArrayList<>();
    final Map<String, Map<String, Object>> invoices = new LinkedHashMap<>();
    int tokens;
    boolean down;
    /** What it says is left; it does not say so when this is null, and never counts by itself. */
    String quota = "500";
    int usageCalls;
    /** Takes the next request and loses the answer. */
    boolean loseAnswer;
    /** What the next request is answered with: status, code; without a code it is no JSON. */
    Object[] refuse;
    /** What that request asked for. */
    Object refused;
    /** What the requests end with instead of an invoice. */
    String fail;
    String providerStatus = "4";
    String taxCode = "M1-26-ABCDE-00000000001";
    List<Map<String, Object>> stores = List.of();
    List<Map<String, Object>> templates = List.of(template("1", "C26TSE"), template("2", "C26TSE"), template("1", "C25TSE"));

    private final Map<String, Object> requests = new HashMap<>();
    private String token;

    static Map<String, Object> template(String form, String series) { return Map.of("template_code", form, "invoice_series", series); }

    int sends() { return sent.size(); }

    @Override public Response get(String url) { throw new AssertionError("without a token: " + url); }
    @Override public Response postJson(String url, String json) { throw new AssertionError("without a token: " + url); }

    @Override
    public Response get(String url, Map<String, String> headers) {
        String path = url.replaceFirst("https://[^/]+", "");
        calls.add(url);
        if (down) throw new IllegalStateException("connection refused");
        if (!("Bearer " + token).equals(headers.get("Authorization"))) return error(401, "TOKEN_EXPIRED");
        if (path.startsWith("/v1/provider-accounts?")) return data(Map.of("items", List.of(Map.of("id", "ACC", "active", true), Map.of("id", "OLD", "active", false))));
        if (path.equals("/v1/provider-accounts/ACC")) return data(Map.of("id", "ACC", "active", true, "templates", templates));
        if (path.equals("/v1/business-locations")) return data(stores);
        if (path.equals("/v1/usage")) {
            usageCalls++;
            return quota == null ? error(500, "INTERNAL") : data(Map.of("quota_remaining", quota));
        }
        if (path.startsWith("/v1/invoices/create/check/")) {
            Object request = requests.get(path.substring("/v1/invoices/create/check/".length()));
            return request == null ? error(404, "NOT_FOUND") : data(request);
        }
        Map<String, Object> invoice = invoices.get(path.substring("/v1/invoices/".length()));
        return invoice == null ? error(404, "NOT_FOUND") : data(invoice);
    }

    @Override
    public Response postJson(String url, String json, Map<String, String> headers) {
        if (down) throw new IllegalStateException("connection refused");
        if (url.endsWith("/v1/token")) {
            String basic = "Basic " + Base64.getEncoder().encodeToString(("shop:" + SECRET).getBytes(StandardCharsets.UTF_8));
            if (!basic.equals(headers.get("Authorization"))) return error(401, "BAD_REQUEST");
            token = "token-" + ++tokens;
            return data(Map.of("access_token", token, "token_type", "Bearer", "expires_in", 86400));
        }
        calls.add(url);
        if (!("Bearer " + token).equals(headers.get("Authorization"))) return error(401, "TOKEN_EXPIRED");
        Object body = Json.read(json);
        String reference = Json.text(body, "reference_code");
        if (refuse != null) {
            Object[] with = refuse;
            refused = body;
            refuse = null;
            return with[1] == null ? new Response((Integer) with[0], "<html>Bad gateway</html>") : error((Integer) with[0], (String) with[1]);
        }
        if (invoices.containsKey(reference)) return error(409, "EINVOICE_DOCUMENT_EXISTED");
        sent.add(body);
        String request = "request-" + sent.size();
        requests.put(request, Json.object("reference_code", reference, "status", "Pending", "message", "..."));
        if (loseAnswer) {
            loseAnswer = false;
            throw new IllegalStateException("timed out");
        }
        return new Response(url.endsWith("adjust") ? 202 : 200, Json.write(Map.of("success", true, "data", Map.of("tracking_code", request))));
    }

    /** As another account or environment, which knows nothing of all this. */
    void forgetEverything() {
        invoices.clear();
        requests.clear();
    }

    /** The background worker of SePay comes round. */
    void work() {
        for (int i = 0; i < sent.size(); i++) {
            String request = "request-" + (i + 1);
            Object body = sent.get(i);
            String reference = Json.text(body, "reference_code");
            if (!"Pending".equals(Json.text(requests.get(request), "status"))) continue;
            if (fail != null) {
                requests.put(request, Map.of("reference_code", reference, "status", "Failed", "message", fail));
                continue;
            }
            BigDecimal net = BigDecimal.ZERO;
            BigDecimal tax = BigDecimal.ZERO;
            for (Object item : Json.list(body, "items")) {
                BigDecimal line = number(item, "quantity").multiply(number(item, "unit_price")).subtract(number(item, "discount_amount"));
                net = net.add(line.setScale(0, RoundingMode.HALF_UP));
                tax = tax.add(number(item, "tax_amount"));
            }
            invoices.put(reference, Json.object("reference_code", reference, "invoice_number", String.valueOf(invoices.size() + 1), "invoice_series", "C26TSE",
                    "issued_date", LocalDate.ofInstant(now, SepayEInvoice.VIETNAM).toString(), "pdf_url", "https://pdf/" + reference, "status", "issued",
                    "tax_authority_code", taxCode, "provider_status", providerStatus, "total_before_tax", net, "tax_amount", tax, "total_amount", number(body, "total_amount"), "buyer", buyer(body)));
            requests.put(request, Map.of("reference_code", reference, "status", "Success", "message", "ok"));
        }
    }

    /** An adjustment has the buyer of its original. */
    private Object buyer(Object body) {
        Object own = Json.at(body, "buyer");
        Map<String, Object> original = invoices.get(String.valueOf(Json.text(body, "original_invoice_reference_code")));
        return own != null || original == null ? own : original.get("buyer");
    }

    private static BigDecimal number(Object json, String field) { return Json.at(json, field) instanceof BigDecimal n ? n : BigDecimal.ZERO; }

    private static Response data(Object data) { return new Response(200, Json.write(Map.of("success", true, "data", data))); }

    private static Response error(int status, String code) {
        return new Response(status, Json.write(Map.of("success", false, "error", Map.of("code", code, "message", "Lỗi \"" + code + "\""))));
    }

    @Override public ZoneId getZone() { return SepayEInvoice.VIETNAM; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return now; }
}
