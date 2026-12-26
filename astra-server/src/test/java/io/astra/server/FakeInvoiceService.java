package io.astra.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** An invoice service outside the platform, which speaks like the partner sandbox and can be made to misbehave. */
final class FakeInvoiceService implements AutoCloseable {

    /** An invoice it issued. */
    record Issued(String receipt, String number, JsonNode request) { }

    private static final ObjectMapper JSON = new ObjectMapper();

    final List<Issued> issued = new CopyOnWriteArrayList<>();
    final List<Issued> trials = new CopyOnWriteArrayList<>();
    /** The receipts it was asked for, in order and with repeats; trials are left out. */
    final List<String> asked = new CopyOnWriteArrayList<>();
    /** Receipts whose next request is answered only after this many milliseconds, although the invoice is issued at once. */
    final Map<String, Integer> slow = new ConcurrentHashMap<>();
    /** Receipts it fails on without issuing anything. */
    final Set<String> broken = ConcurrentHashMap.newKeySet();
    /** Only accepts receipts at first; it issues one when it is asked again after it was finished, and trials when asked again. */
    volatile boolean background;
    final Set<String> finished = ConcurrentHashMap.newKeySet();
    /** What it was told about earlier calls, for each call but trials. */
    final List<String> earlier = new CopyOnWriteArrayList<>();
    /** Issues anew whenever it is asked. */
    volatile boolean forgetful;
    volatile boolean down;

    private final Map<String, Issued> byReceipt = new ConcurrentHashMap<>();
    private final AtomicInteger numbers = new AtomicInteger();
    private final HttpServer server;

    FakeInvoiceService() {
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

    Issued issue(String receipt, JsonNode request) {
        boolean trial = request.path("trial").asBoolean();
        java.util.function.Function<String, Issued> anew = r -> {
            Issued i = new Issued(r, (trial ? "T" : "") + numbers.incrementAndGet(), request);
            (trial ? trials : issued).add(i);
            return i;
        };
        return forgetful ? anew.apply(receipt) : byReceipt.computeIfAbsent(receipt, anew);
    }

    private void answer(HttpExchange http) throws IOException {
        JsonNode request = JSON.readTree(http.getRequestBody().readAllBytes());
        String receipt = request.path("receipt").asText();
        if (!request.path("trial").asBoolean()) asked.add(receipt);
        if (down || broken.contains(receipt)) {
            reply(http, 503, "{}");
            return;
        }
        if (request.path("buyer").path("tax_code").asText("").equals("123")) {
            reply(http, 422, "{\"error\":\"tax code of the buyer\"}");
            return;
        }
        if (background) {
            boolean trial = request.path("trial").asBoolean();
            if (!trial) earlier.add(request.path("call").asText() + " " + request.path("tracking").asText() + " " + http.getRequestHeaders().getFirst("Authorization"));
            if (!(trial ? request.path("call").asText().equals("resume") : finished.contains(receipt))) {
                reply(http, 202, "{\"tracking\":\"T-" + receipt.substring(0, 4) + "\"}");
                return;
            }
        }
        Issued i = issue(receipt, request);
        Integer wait = slow.remove(receipt);
        if (wait != null) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        reply(http, 200, "{\"series\":\"S1\",\"number\":\"" + i.number() + "\",\"authority_code\":\"A-" + i.number() + "\",\"lookup\":\"L-" + i.number()
                + "\",\"issued_at\":\"2026-12-25T10:00:00+07:00\"}");
    }

    private static void reply(HttpExchange http, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try (http) {
            http.sendResponseHeaders(status, bytes.length);
            http.getResponseBody().write(bytes);
        }
    }

    @Override
    public void close() { server.stop(0); }
}
