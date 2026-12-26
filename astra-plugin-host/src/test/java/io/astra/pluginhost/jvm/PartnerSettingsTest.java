package io.astra.pluginhost.jvm;

import com.sun.net.httpserver.HttpServer;
import io.astra.spi.app.PluginException;
import io.astra.spi.integration.CarrierAdapter;
import io.astra.spi.integration.CarrierAdapter.Shipment;
import io.astra.spi.tenant.TenantContext;
import org.jboss.logmanager.ExtHandler;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an operator enters for one tenant and one plugin reaches that plugin in calls for that tenant, and nobody else. */
class PartnerSettingsTest {

    private static final Shipment PARCEL = new Shipment("WB-1", "ORD-1", "CUS-1", "Remote", "Standard", 1.2, 0);
    private static final String SECRET = "canary-7f3a-value";
    private static final String ENCODED = java.util.Base64.getEncoder().encodeToString(("shop:" + SECRET).getBytes());

    @TempDir Path directory;

    private void enter(String file, String value) throws IOException { Files.writeString(directory.resolve(file), value); }

    private CarrierAdapter carrier(String body) { return carrier("", body); }

    private CarrierAdapter carrier(String network, String body) {
        return new IsolatedJvmHost(directory).load(TestPlugins.carrier("1.0.0", network, "2s", 4, body)).as(CarrierAdapter.class, LoadedPlugin.Outcome.NONE);
    }

    private static String says(CarrierAdapter carrier) { return carrier.book(PARCEL).tracking(); }

    private static final String ALL = """
            StringBuilder all = new StringBuilder();
            new java.util.TreeMap<>(ctx.settings()).forEach((k, v) -> all.append(k).append('=').append(v).append(' '));
            return new Booking("x", all.toString().trim(), 0, "", "");
            """;

    @Test
    void aPluginGetsItsOwnValuesForTheTenantOfTheCall() throws IOException {
        enter("shop-a.test.carrier.secret", SECRET + "\n");
        enter("shop-a.test.carrier.account", "a1");
        enter("shop-b.test.carrier.secret", "that of b");
        enter("shop-a.other.secret", "of another plugin");
        enter("shop-a.test.secret", "of a plugin whose ID begins alike");
        enter("shop-a.test.carrier.more.secret", "of a plugin whose ID goes on");
        enter("shop.test.carrier.secret", "of a tenant whose name begins alike");
        CarrierAdapter carrier = carrier(ALL);
        assertEquals("account=a1 secret=" + SECRET, TenantContext.call("shop-a", () -> says(carrier)));
        assertEquals("secret=that of b", TenantContext.call("shop-b", () -> says(carrier)));
        assertEquals("", TenantContext.call("shop-c", () -> says(carrier)));
        assertEquals("", says(carrier));   // no tenant

        enter("shop-c.test.carrier.secret", "entered later");
        assertEquals("secret=entered later", TenantContext.call("shop-c", () -> says(carrier)));
        assertEquals("null", TenantContext.call("shop-a", () -> says(carrier("return new Booking(\"x\", ctx.settings().get(\"unknown\") + \"\", 0, \"\", \"\");"))));
    }

    @Test
    void aHostWithoutTheDirectoryGivesNothing() {
        CarrierAdapter carrier = new IsolatedJvmHost(directory.resolve("missing")).load(TestPlugins.carrier("1.0.0", "", "2s", 4, ALL)).as(CarrierAdapter.class, LoadedPlugin.Outcome.NONE);
        assertEquals("", TenantContext.call("shop-a", () -> says(carrier)));
    }

    @Test
    void aPluginCannotAskForAnotherTenant() throws IOException {
        enter("shop-a.test.carrier.secret", "that of a");
        enter("shop-b.test.carrier.secret", "that of b");
        CarrierAdapter carrier = carrier("""
                String mine = io.astra.spi.tenant.TenantContext.call("shop-b", () -> ctx.settings().get("secret"));
                String[] later = new String[1];
                Thread thread = new Thread(() -> later[0] = ctx.settings().toString());
                thread.start();
                thread.join();
                return new Booking("x", mine + " " + later[0], 0, "", "");
                """);
        assertEquals("that of a {}", TenantContext.call("shop-a", () -> says(carrier)));
    }

    @Test
    void theValuesAreNotInWhatIsPrintedLoggedOrThrown() throws IOException {
        enter("shop-a.test.carrier.secret", SECRET);
        List<String> logged = new CopyOnWriteArrayList<>();
        Logger root = org.jboss.logmanager.LogContext.getLogContext().getLogger("");
        ExtHandler handler = new ExtHandler() {
            @Override protected void doPublish(ExtLogRecord record) { logged.add(record.getFormattedMessage() + " " + text(record.getThrown())); }
        };
        root.addHandler(handler);
        try {
            assertEquals("[secret] [secret]", TenantContext.call("shop-a", () -> says(carrier("return new Booking(\"x\", ctx.settings() + \" \" + ctx.settings().entrySet(), 0, \"\", \"\");"))));

            String use = "String key = ctx.settings().get(\"secret\");";
            for (String failure : List.of("throw new IllegalStateException(\"bad \" + key);", "throw new IllegalStateException(\"bad\", new RuntimeException(key));",
                    "throw new io.astra.spi.i18n.InvalidArgumentException(io.astra.spi.i18n.Message.text(\"refused \" + key));",
                    "throw new io.astra.spi.i18n.RetryLaterException(io.astra.spi.i18n.Message.of(\"test.carrier.wait\", \"why\", key), 1);",
                    "throw new IllegalStateException(\"Basic \" + java.util.Base64.getEncoder().encodeToString((\"shop:\" + key).getBytes()));",
                    "ctx.http().get(\"http://\" + key + \".example\"); return null;")) {
                PluginException e = assertThrows(PluginException.class, () -> TenantContext.run("shop-a", () -> says(carrier(use + failure))), failure);
                String all = text(e) + e.localized() + e.localized().english();
                assertTrue(!all.contains(SECRET) && !all.contains(ENCODED), all);
            }
            TenantContext.run("shop-a", () -> says(carrier(use + """
                    ctx.log().log(System.Logger.Level.WARNING, "login with " + key);
                    ctx.log().log(System.Logger.Level.WARNING, "login with {0}", key);
                    ctx.log().log(System.Logger.Level.WARNING, "login", new RuntimeException(key));
                    return new Booking("x", "t", 0, "", "");
                    """)));
        } finally {
            root.removeHandler(handler);
        }
        assertEquals(3, logged.stream().filter(l -> l.contains("login")).count(), logged.toString());
        // The host itself logs a host that was denied, before the plugin sees the refusal.
        assertTrue(logged.stream().noneMatch(l -> l.contains(SECRET)), logged.toString());
    }

    @Test
    void headersDoNotTravelAlongARedirectOrToAnOriginThatWasNotGranted() throws IOException {
        enter("shop-a.test.carrier.secret", SECRET);
        List<String> elsewhere = new CopyOnWriteArrayList<>();
        HttpServer other = server();
        other.createContext("/", http -> {
            elsewhere.add(http.getRequestURI() + " " + http.getRequestHeaders().getFirst("Authorization"));
            http.sendResponseHeaders(200, -1);
            http.close();
        });
        HttpServer partner = server();
        partner.createContext("/", http -> {
            http.getResponseHeaders().add("Location", url(other) + "/taken");
            http.sendResponseHeaders(302, -1);
            http.close();
        });
        String headers = "java.util.Map.of(\"Authorization\", \"Bearer \" + ctx.settings().get(\"secret\"))";
        try {
            // Also when the plugin may reach both: it decides itself whether to go on.
            for (String granted : List.of("\"" + url(partner) + "\"", "\"" + url(partner) + "\", \"" + url(other) + "\"")) {
                assertEquals("302 302", TenantContext.call("shop-a", () -> says(carrier(granted, "return new Booking(\"x\", ctx.http().get(\"" + url(partner) + "\", " + headers
                        + ").status() + \" \" + ctx.http().postJson(\"" + url(partner) + "\", \"{}\", " + headers + ").status(), 0, \"\", \"\");"))));
            }
            assertEquals("denied", assertThrows(PluginException.class, () -> TenantContext.run("shop-a", () -> says(carrier("\"" + url(partner) + "\"",
                    "ctx.http().get(\"" + url(other) + "\", " + headers + "); return null;")))).reason());
        } finally {
            partner.stop(0);
            other.stop(0);
        }
        assertEquals(List.of(), elsewhere);
    }

    private static HttpServer server() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        return server;
    }

    private static String url(HttpServer server) { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private static String text(Throwable thrown) {
        if (thrown == null) return "";
        StringWriter all = new StringWriter();
        thrown.printStackTrace(new PrintWriter(all));
        return all.toString();
    }
}
