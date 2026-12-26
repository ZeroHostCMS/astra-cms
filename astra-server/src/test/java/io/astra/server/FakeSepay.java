package io.astra.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * SePay over HTTP as far as the plugin asks it, for several clients that know nothing of each other's invoices: shops, or the
 * environments of one shop. It finishes a request at once unless told otherwise.
 */
final class FakeSepay implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Client secret by client ID. */
    final Map<String, String> shops = new ConcurrentHashMap<>();
    /** Client ID and receipt of every request to make an invoice. */
    final List<String> sent = new CopyOnWriteArrayList<>();
    /** What was in these requests, by receipt. */
    final Map<String, JsonNode> bodies = new ConcurrentHashMap<>();
    volatile boolean quotaUsedUp;
    /** Requests stay pending as long as this is set. */
    volatile boolean slow;
    /** What requests end with instead of an invoice. */
    volatile String fail;
    /** Clients that are let in and then never get an answer. */
    final Set<String> hanging = ConcurrentHashMap.newKeySet();

    private final Map<String, JsonNode> invoices = new ConcurrentHashMap<>();
    private final HttpServer server;

    FakeSepay() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::answer);
        server.start();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private void answer(HttpExchange http) throws IOException {
        String path = http.getRequestURI().getPath();
        String authorization = String.valueOf(http.getRequestHeaders().getFirst("Authorization"));
        JsonNode body = JSON.readTree(http.getRequestBody().readAllBytes());
        if (path.equals("/v1/token")) {
            String[] login = new String(Base64.getDecoder().decode(authorization.replace("Basic ", "")), StandardCharsets.UTF_8).split(":", 2);
            if (login[1].equals(shops.get(login[0]))) reply(http, 200, Map.of("data", Map.of("access_token", "of-" + login[0], "expires_in", 86400)));
            else error(http, 401, "BAD_REQUEST");
            return;
        }
        String shop = authorization.replace("Bearer of-", "");
        if (hanging.contains(shop)) {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            http.close();
            return;
        }
        if (!shops.containsKey(shop)) {
            error(http, 401, "UNAUTHORIZED");
        } else if (path.equals("/v1/provider-accounts")) {
            reply(http, 200, Map.of("data", Map.of("items", List.of(Map.of("id", "ACC", "active", true)))));
        } else if (path.equals("/v1/provider-accounts/ACC")) {
            String series = "C" + today().format(DateTimeFormatter.ofPattern("yy")) + "TSE";
            reply(http, 200, Map.of("data", Map.of("id", "ACC", "templates", List.of(Map.of("template_code", "1", "invoice_series", series), Map.of("template_code", "2", "invoice_series", series)))));
        } else if (path.equals("/v1/business-locations")) {
            reply(http, 200, Map.of("data", List.of()));
        } else if (path.equals("/v1/usage")) {
            reply(http, 200, Map.of("data", Map.of("quota_remaining", "500")));
        } else if (path.equals("/v1/invoices/create") || path.equals("/v1/invoices/adjust")) {
            if (quotaUsedUp) {
                error(http, 500, "QUOTA_HAS_BEEN_USERD_UP");
                return;
            }
            String receipt = body.path("reference_code").asText();
            sent.add(shop + " " + receipt);
            bodies.put(receipt, body);
            long total = body.path("total_amount").asLong();
            long tax = 0;
            for (JsonNode item : body.path("items")) tax += item.path("tax_amount").asLong();
            ObjectNode amounts = JSON.valueToTree(Map.of("total_before_tax", total - tax, "tax_amount", tax, "total_amount", total));
            if (fail == null) invoices.put(shop + " " + receipt, amounts.setAll((ObjectNode) JSON.valueToTree(Map.of("reference_code", receipt, "invoice_number", String.valueOf(sent.size()), "invoice_series", "C26TSE",
                    "issued_date", today().toString(), "status", "issued", "tax_authority_code", "M1", "provider_status", "4", "pdf_url", "https://pdf/" + sent.size(),
                    "buyer", body.has("buyer") ? body.path("buyer") : invoices.getOrDefault(shop + " " + body.path("original_invoice_reference_code").asText(), JSON.createObjectNode()).path("buyer")))));
            reply(http, 200, Map.of("data", Map.of("tracking_code", receipt)));
        } else if (path.startsWith("/v1/invoices/create/check/")) {
            String receipt = path.substring("/v1/invoices/create/check/".length());
            if (!sent.contains(shop + " " + receipt)) error(http, 404, "NOT_FOUND");
            else if (slow) reply(http, 200, Map.of("data", Map.of("status", "Pending")));
            else if (fail != null) reply(http, 200, Map.of("data", Map.of("status", "Failed", "message", fail)));
            else reply(http, 200, Map.of("data", Map.of("status", "Success")));
        } else {
            JsonNode invoice = slow ? null : invoices.get(shop + " " + path.replace("/v1/invoices/", ""));
            if (invoice == null) error(http, 404, "NOT_FOUND");
            else reply(http, 200, Map.of("data", invoice));
        }
    }

    private static LocalDate today() { return LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")); }

    private static void error(HttpExchange http, int status, String code) throws IOException { reply(http, status, Map.of("error", Map.of("code", code, "message", "Lỗi"))); }

    private static void reply(HttpExchange http, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        try (http) {
            http.sendResponseHeaders(status, bytes.length);
            http.getResponseBody().write(bytes);
        }
    }

    @Override
    public void close() { server.stop(0); }
}
