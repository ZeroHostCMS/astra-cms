package vn.einvoice.retail;

import io.astra.spi.app.PluginContext;
import io.astra.spi.i18n.Catalog;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Messages;
import io.astra.spi.integration.PartnerHttp;
import io.astra.spi.integration.RetailInvoiceProvider.Buyer;
import io.astra.spi.integration.RetailInvoiceProvider.Invoice;
import io.astra.spi.integration.RetailInvoiceProvider.Line;
import io.astra.spi.integration.RetailInvoiceProvider.Original;
import io.astra.spi.integration.RetailInvoiceProvider.Payment;
import io.astra.spi.integration.RetailInvoiceProvider.Receipt;
import io.astra.spi.integration.RetailInvoiceProvider.Seller;
import io.astra.spi.integration.RetailInvoiceProvider.Status;
import io.astra.spi.integration.RetailInvoiceProvider.Store;
import io.astra.spi.integration.RetailInvoiceProvider.TaxMethod;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetailEInvoiceVnTest {

    private static final String ISSUED = "{\"status\":\"issued\",\"series\":\"1C26MAA\",\"number\":\"00000007\",\"authority_code\":\"SANDBOX-7\",\"lookup\":\"R1\","
            + "\"issued_at\":\"2026-12-25T10:00:00+07:00\"}";

    private final StringBuilder sent = new StringBuilder();

    private RetailEInvoiceVn answering(int status, String body) {
        RetailEInvoiceVn plugin = new RetailEInvoiceVn();
        plugin.start(new PluginContext() {
            @Override public String identity() { return "test@0"; }
            @Override public Map<String, String> config() { return Map.of("symbol-letters", "QC", "consumer", "consumer"); }
            @Override public Messages messages() { return Catalog.installed()::format; }
            @Override public System.Logger log() { return System.getLogger("test"); }
            @Override public PartnerHttp http() {
                return new PartnerHttp() {
                    @Override public Response get(String url) { throw new UnsupportedOperationException(url); }
                    @Override public Response postJson(String url, String json) {
                        sent.append(url).append(' ').append(json);
                        return new Response(status, body);
                    }
                };
            }
        });
        return plugin;
    }

    private static Receipt receipt(String currency, Buyer buyer, Line line) {
        return new Receipt("id-1", "K1-261225-0001", OffsetDateTime.parse("2026-12-25T09:59:00+07:00"), new Seller("Quán", "0101234567", "Hà Nội"),
                new Store("S1", "Quán \"A\"", "x\ny"), "K1", buyer, currency, TaxMethod.DEDUCTION, List.of(line), 0, line.net(), line.tax(),
                List.of(new Payment("Cash", line.net())), false);
    }

    @Test
    void amountsArePassedOnAsTheyAreOnTheReceipt() {
        Line line = new Line("CHERRY", "Cherry", new BigDecimal("0.35"), "kg", 120_000, 0, 42_000, new BigDecimal("8"), 3_111);
        Invoice invoice = answering(200, ISSUED).issue(receipt("VND", null, line));
        assertEquals(new Invoice(Status.ISSUED, "1C26MAA", "00000007", "SANDBOX-7", "R1", OffsetDateTime.parse("2026-12-25T10:00:00+07:00")), invoice);
        assertTrue(sent.toString().startsWith("http://partner-sandbox:8090/tax/vn/retail-invoices {\"receipt\":\"id-1\",\"trial\":false,"), sent.toString());
        assertTrue(sent.toString().contains("\"quantity\":0.35,\"unit\":\"kg\",\"unit_price\":120000,\"discount\":0,\"amount\":42000,\"vat_rate\":8,\"vat\":3111"), sent.toString());
        assertTrue(sent.toString().contains("\"buyer\":{\"name\":\"consumer\"}") && sent.toString().contains("Quán \\\"A\\\"\",\"address\":\"x\\u000ay"), sent.toString());
    }

    @Test
    void aCorrectionNamesTheInvoiceItCorrectsAndAnExemptLineHasNoRate() {
        Line line = new Line("BOOK", "Sách", BigDecimal.ONE, "cuốn", 50_000, 0, 50_000, null, 0);
        Invoice first = new Invoice(Status.ISSUED, "1C26MAA", "00000003", null, null, OffsetDateTime.parse("2026-12-24T10:00:00+07:00"));
        answering(200, ISSUED).correct(receipt("VND", new Buyer("An", null, null, null), line), new Original("id-0", "K1-261224-0009", first, 2));
        assertTrue(sent.toString().contains("/tax/vn/retail-corrections"), sent.toString());
        assertTrue(sent.toString().contains("\"quantity\":-1,\"unit\":\"cuốn\",\"unit_price\":50000,\"discount\":0,\"amount\":-50000,\"vat_rate\":null,\"vat\":0"), sent.toString());
        assertTrue(sent.toString().contains("\"total\":-50000,\"vat\":0,\"payments\":[{\"method\":\"Cash\",\"amount\":-50000}],\"reason\":5"), sent.toString());
        assertTrue(sent.toString().contains("\"number\":\"00000003\",\"issued_at\":\"2026-12-24T10:00+07:00\",\"correction\":2"), sent.toString());
    }

    @Test
    void theFormFollowsTheTaxMethodAndTheSymbolTheYear() {
        Line line = new Line("TEA", "Trà", BigDecimal.ONE, null, 50_000, 0, 50_000, null, 0);
        Receipt r = receipt("VND", null, line);
        String year = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).toString().substring(2, 4);
        answering(200, ISSUED).issue(r);
        assertTrue(sent.toString().contains("\"series\":\"1C" + year + "MQC\",\"tax_method\":\"deduction\""), sent.toString());
        answering(200, ISSUED).issue(new Receipt(r.id(), r.number(), r.time(), r.seller(), r.store(), r.register(), null, "VND", TaxMethod.DIRECT, r.lines(), 0, r.total(), 0,
                r.payments(), false));
        assertTrue(sent.toString().contains("\"series\":\"2C" + year + "MQC\",\"tax_method\":\"direct\""), sent.toString());
    }

    @Test
    void whatCanBeCorrectedIsRefusedAndEverythingElseFails() {
        Line line = new Line("BOOK", "Sách", BigDecimal.ONE, null, 50_000, 0, 50_000, null, 0);
        assertEquals("retail-einvoice-vn.currency-not-vnd",
                assertThrows(InvalidArgumentException.class, () -> answering(200, ISSUED).issue(receipt("USD", null, line))).localized().code());
        assertEquals("retail-einvoice-vn.refused",
                assertThrows(InvalidArgumentException.class, () -> answering(422, "{\"error\":\"no\"}").issue(receipt("VND", null, line))).localized().code());
        assertEquals("retail-einvoice-vn.sandbox-failed",
                assertThrows(LocalizedException.class, () -> answering(500, "").issue(receipt("VND", null, line))).localized().code());
        assertEquals("retail-einvoice-vn.answer-incomplete",
                assertThrows(LocalizedException.class, () -> answering(200, "{}").issue(receipt("VND", null, line))).localized().code());
    }
}
