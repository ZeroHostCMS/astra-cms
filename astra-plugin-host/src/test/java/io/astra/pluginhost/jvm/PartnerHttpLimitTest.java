package io.astra.pluginhost.jvm;

import com.sun.net.httpserver.HttpServer;
import io.astra.spi.app.PluginException;
import io.astra.spi.integration.CarrierAdapter;
import io.astra.spi.integration.CarrierAdapter.Shipment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A partner that does not answer costs a plugin one request and not its whole call, so that it can still say what it knows. */
class PartnerHttpLimitTest {

    private static final Shipment PARCEL = new Shipment("WB-1", "ORD-1", "CUS-1", "Remote", "Standard", 1.2, 0);

    private final AtomicInteger requests = new AtomicInteger();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer partner;

    @BeforeEach
    void start() throws IOException {
        partner = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        partner.setExecutor(threads);
        partner.createContext("/silent", http -> {
            requests.incrementAndGet();
            sleep(20_000);
            http.close();
        });
        partner.createContext("/drips", http -> {   // its headers arrive at once, and its body never ends
            requests.incrementAndGet();
            http.sendResponseHeaders(200, 0);
            for (int i = 0; i < 200; i++) {
                http.getResponseBody().write('x');
                http.getResponseBody().flush();
                sleep(100);
            }
            http.close();
        });
        partner.createContext("/large", http -> {
            byte[] tooMuch = new byte[GrantedPartnerHttp.MAX_BODY_BYTES + 1];
            http.sendResponseHeaders(200, tooMuch.length);
            http.getResponseBody().write(tooMuch);
            http.close();
        });
        partner.createContext("/fine", http -> {
            byte[] body = "được".getBytes(StandardCharsets.UTF_8);
            http.sendResponseHeaders(200, body.length);
            http.getResponseBody().write(body);
            http.close();
        });
        partner.start();
    }

    @AfterEach
    void stop() {
        threads.shutdownNow();
        partner.stop(0);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private String url() { return "http://127.0.0.1:" + partner.getAddress().getPort(); }

    private String says(String limits, String body) {
        return new IsolatedJvmHost().load(TestPlugins.carrier("1.0.0", "\"" + url() + "\"", limits, 4, body)).as(CarrierAdapter.class, LoadedPlugin.Outcome.NONE).book(PARCEL).tracking();
    }

    private String asks(String path) {
        return "try { return new Booking(\"x\", ctx.http().get(\"" + url() + path + "\").body(), 0, \"\", \"\"); }"
                + " catch (RuntimeException e) { return new Booking(\"x\", \"knows: \" + e.getMessage(), 0, \"\", \"\"); }";
    }

    @Test
    void aRequestEndsBeforeTheCallDoesAlsoWhenItsBodyNeverEnds() {
        assertEquals("được", says("8s, http-timeout: 2s", asks("/fine")));
        for (String path : new String[] {"/silent", "/drips"}) {
            String known = says("8s, http-timeout: 500ms", asks(path));
            assertTrue(known.startsWith("knows: test.carrier@1.0.0 could not reach " + url() + path), known);
        }
        assertTrue(says("8s, http-timeout: 2s", asks("/large")).startsWith("knows: "));
        // Without a limit of its own a request has as long as the call, which then ends first or at the same time.
        assertTrue(says("8s", asks("/fine")).equals("được"));
    }

    @Test
    void aRequestIsNotStartedWhenTheCallCannotWaitForItsEnd() {
        String late = "try { Thread.sleep(700); } catch (InterruptedException e) { throw new RuntimeException(e); } return new Booking(\"x\", ctx.http().postJson(\"" + url() + "/silent\", \"{}\").body(), 0, \"\", \"\");";
        PluginException e = assertThrows(PluginException.class, () -> says("4s, http-timeout: 3500ms", late));
        assertEquals("later plugin.no-time-left", e.reason() + " " + e.localized().code());
        assertEquals(0, requests.get());
    }
}
