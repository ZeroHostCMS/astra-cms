package kh.einvoice.astra;

import io.astra.spi.app.PluginContext;
import io.astra.spi.i18n.Catalog;
import io.astra.spi.i18n.Messages;
import io.astra.spi.integration.CapabilityDeniedException;
import io.astra.spi.integration.PartnerHttp;
import org.junit.jupiter.api.Test;

import io.astra.spi.i18n.InvalidArgumentException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.astra.spi.integration.EInvoiceProvider.InvoiceRequest;
import io.astra.spi.integration.EInvoiceProvider.IssuedInvoice;
import io.astra.spi.integration.EInvoiceProvider.Line;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EInvoiceKhTest {

    @Test
    void usdWithVatAtTenPercentAndTheRielEquivalent() {
        FakeContext ctx = new FakeContext("{\"number\":\"KH-INV-2026-000001\",\"lookup\":\"KH-1\",\"status\":\"issued\"}");
        EInvoiceKh kh = new EInvoiceKh();
        kh.start(ctx);
        IssuedInvoice inv = kh.issue(new InvoiceRequest("ORD-1", "Angkor Mart", "", "VND", List.of(new Line("Delivery", 1, 50_800))));
        assertEquals(200, inv.subtotal());      // 50,800 VND at 25,400 per USD = 2.00 USD
        assertEquals(20, inv.vat());
        assertEquals(220, inv.total());
        assertEquals("USD", inv.currency());
        assertTrue(ctx.calls.getFirst().contains("\"total_khr\":9020"), ctx.calls.getFirst());
    }

    @Test
    void dollarsAreInvoicedAsTheyAreAndUnknownCurrenciesRefused() {
        FakeContext ctx = new FakeContext("{\"number\":\"KH-INV-2026-000002\",\"lookup\":\"KH-2\",\"status\":\"issued\"}");
        EInvoiceKh kh = new EInvoiceKh();
        kh.start(ctx);
        assertEquals(1234, kh.issue(new InvoiceRequest("ORD-2", "Angkor Mart", "", "USD", List.of(new Line("Delivery", 1, 1234)))).subtotal());
        assertEquals(200, kh.issue(new InvoiceRequest("ORD-3", "Angkor Mart", "", "KHR", List.of(new Line("Delivery", 1, 820_000)))).subtotal());
        InvalidArgumentException e = assertThrows(InvalidArgumentException.class,
                () -> kh.issue(new InvoiceRequest("ORD-4", "Angkor Mart", "", "THB", List.of(new Line("Delivery", 1, 100)))));
        assertEquals("einvoice-kh.currency-unsupported", e.localized().code());
    }

    /** A context whose HTTP answers like the sandbox and records what was asked. */
    static final class FakeContext implements PluginContext {
        final List<String> calls = new ArrayList<>();
        final String answer;
        FakeContext(String answer) { this.answer = answer; }
        @Override public String identity() { return "test@0"; }
        @Override public Map<String, String> config() { return Map.of(); }
        @Override public Messages messages() { return Catalog.installed()::format; }
        @Override public System.Logger log() { return System.getLogger("test"); }
        @Override public PartnerHttp http() {
            return new PartnerHttp() {
                @Override public Response get(String url) {
                    calls.add("GET " + url);
                    if (!url.startsWith("http://partner-sandbox:8090")) throw new CapabilityDeniedException("not granted: " + url);
                    return new Response(200, answer);
                }
                @Override public Response postJson(String url, String json) { calls.add("POST " + url + " " + json); return new Response(200, answer); }
            };
        }
    }
}
