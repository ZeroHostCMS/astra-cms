package io.astra.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.astra.apps.pos.Cart;
import io.astra.apps.pos.InvoiceReceiptsAccess;
import io.astra.apps.pos.PriceBooks;
import io.astra.apps.pos.Priced;
import io.astra.doctype.jobs.TenantJobRunner;
import io.astra.doctype.stock.StockLedgerStore;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.pluginhost.jvm.IsolatedJvmHost;
import io.astra.pluginhost.jvm.LoadedPlugin;
import io.astra.pluginhost.jvm.TestPlugins;
import io.astra.kernel.tenant.RequestCaller;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.integration.EInvoiceProvider;
import io.astra.spi.integration.RetailInvoiceProvider;
import io.astra.spi.integration.RetailInvoiceProvider.Invoice;
import io.astra.spi.release.Releases;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.jboss.logmanager.ExtHandler;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Currency;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Invoices of receipts: every submitted one gets exactly one, whatever happens to the provider or to a pod on the way. */
@QuarkusTest
class RetailInvoiceTest {

    private static final String AN = "u-an";
    private static final String BINH = "u-binh";
    private static final String BOSS = "u-boss";
    private static final AtomicInteger COUNTER = new AtomicInteger();
    private static final Path SETTINGS = Path.of("target/partner-settings");
    private static final Path PLUGINS = Path.of("../astra-apps/express-integrations");

    @Inject DocumentStore store;
    @Inject StockLedgerStore stock;
    @Inject TenantTransactions tx;
    @Inject TenantJobRunner jobs;
    @Inject BusinessClock clock;
    @Inject ObjectMapper json;
    @Inject Releases releases;
    @Inject IsolatedJvmHost host;
    @Inject InvoiceReceiptsAccess receipts;
    @Inject PriceBooks books;

    private final FakeInvoiceService service = new FakeInvoiceService();

    /** Pods share the work, and another test may have announced one that does none. It counts as alive for ten seconds. */
    @BeforeEach
    void thisPodIsAlone() throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (releases.livePods().size() > 1 && System.nanoTime() < until) Thread.sleep(200);
        assertEquals(List.of(releases.pod()), releases.livePods());
    }

    @AfterEach
    void stop() { service.close(); }

    // --- A shop ---

    private void shop(String tenant, String currency, String taxMethod) {
        TenantContext.run(tenant, () -> {
            store.insert("TenantSettings", Map.of("base_currency", currency, "time_zone", "Asia/Ho_Chi_Minh"), "fixture");
            store.insert("Company", Map.of("legal_name", "Quán \"Cà phê\"", "tax_code", "0101234567", "address", "1 Hàng Bài", "tax_method", taxMethod), "fixture");
            store.insert("UoM", Map.of("code", "CUP", "title", "cup"), "fixture");
            store.insert("UoM", Map.of("code", "KG", "title", "kg", "allow_fractions", true), "fixture");
            store.insert("ItemGroup", Map.of("code", "G", "title", "Group"), "fixture");
            for (String item : List.of("LATTE", "BOOK")) store.insert("Item", Map.of("code", item, "title", "The " + item, "group", "G", "stock_unit", "CUP"), "fixture");
            store.insert("Item", Map.of("code", "CHERRY", "title", "Cherries", "group", "G", "stock_unit", "KG"), "fixture");
            Map.of("152", "Asset", "1111", "Asset", "1381", "Asset", "3381", "Liability", "632", "Expense", "642", "Expense", "511", "Income", "33311", "Liability")
                    .forEach((number, type) -> store.insert("Account", Map.of("account_number", number, "account_name", number, "root_type", type), "fixture"));
            store.insert("Warehouse", Map.of("code", "W1", "title", "Warehouse"), "fixture");
            store.insert("Store", Map.of("code", "S1", "title", "Shop 1", "address", "2 Hàng Bài"), "fixture");
            store.insert("InventoryAccounts", Map.of("inventory_account", "152", "cost_of_goods_sold", "632", "receipt_counterpart", "1111", "issue_expense", "642",
                    "count_shortage", "1381", "count_surplus", "3381"), "fixture");
            store.insert("PosAccounts", Map.of("cash", "1111", "bank", "1111", "revenue", "511", "vat_payable", "33311", "cash_shortage", "1381",
                    "cash_surplus", "3381", "difference_limit", 0), "fixture");
            for (String k : List.of("K1", "K2")) {
                store.insert("PosRegister", Map.of("receipt_prefix", k, "title", k, "store", "S1", "warehouse", "W1", "device", "tablet-" + k), "fixture");
            }
        });
    }

    private String shift(String tenant, String register, String cashier) {
        return TenantContext.call(tenant, () -> store.insert("PosShift", Map.of("register", register, "device", "tablet-" + register, "opening_cash", 0), cashier).name());
    }

    private Map<String, Object> receipt(String shift) {
        Document s = store.get("PosShift", shift).orElseThrow();
        String day = LocalDate.parse(s.getString("business_date")).format(DateTimeFormatter.ofPattern("yyMMdd"));
        UUID random = UUID.randomUUID();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("receipt_id", new UUID(System.currentTimeMillis() << 16 | 0x7000 | random.getMostSignificantBits() & 0xfff, random.getLeastSignificantBits()).toString());
        r.put("receipt_number", "%s-%s-%04d".formatted(s.getString("register"), day, COUNTER.incrementAndGet()));
        r.put("shift", shift);
        r.put("device_time", clock.now().toOffsetDateTime().toString());
        r.put("price_book", "none");
        return r;
    }

    /** {@code item quantity price-of-one rate tax}; the rate {@code -} is none. Sold in the name of who opened the shift. */
    private Document sell(String tenant, String shift, Map<String, Object> buyer, String... lines) {
        return TenantContext.call(tenant, () -> {
            Map<String, Object> r = receipt(shift);
            r.putAll(buyer);
            List<Map<String, Object>> rows = new ArrayList<>();
            BigDecimal total = BigDecimal.ZERO;
            for (String text : lines) {
                String[] p = text.split(" ");
                BigDecimal net = new BigDecimal(p[1]).multiply(new BigDecimal(p[2]));
                Map<String, Object> row = new HashMap<>(Map.of("item", p[0], "quantity", Integer.parseInt(p[1]), "unit_price", new BigDecimal(p[2]), "net", net));
                if (!p[3].equals("-")) row.putAll(Map.of("tax_rate", new BigDecimal(p[3]), "tax", new BigDecimal(p[4])));
                rows.add(row);
                total = total.add(net);
            }
            r.putAll(Map.of("lines", rows, "total", total, "payments", List.of(Map.of("method", "Cash", "amount", total))));
            return submitted(r, store.get("PosShift", shift).orElseThrow().owner());
        });
    }

    private Document latte(String tenant, String shift) { return sell(tenant, shift, Map.of(), "LATTE 2 54000 8 8000"); }

    private Document giveBack(String tenant, String shift, Document original, int pieces, long refund) {
        return TenantContext.call(tenant, () -> {
            Map<String, Object> r = receipt(shift);
            Document.Row line = original.rows("lines").getFirst();
            r.putAll(Map.of("kind", "Return", "original", original.name(), "lines", List.of(Map.of("item", line.getString("item"), "original_line", line.id(), "quantity", pieces)),
                    "payments", List.of(Map.of("method", "Cash", "amount", refund))));
            return submitted(r, BOSS);
        });
    }

    private Document submitted(Map<String, Object> receipt, String owner) {
        store.insert("PosSale", receipt, owner);
        return store.submit("PosSale", (String) receipt.get("receipt_id")).orElseThrow();
    }

    // --- Its invoices ---

    private Document invoice(String tenant, Document receipt) { return TenantContext.call(tenant, () -> store.get("PosInvoice", receipt.name())).orElseThrow(); }

    private String status(String tenant, Document receipt) { return invoice(tenant, receipt).getString("status"); }

    private void set(String tenant, Document receipt, Map<String, Object> fields) {
        TenantContext.run(tenant, () -> store.updateSystemFields("PosInvoice", receipt.name(), store.get("PosInvoice", receipt.name()).orElseThrow().version(), fields).orElseThrow());
    }

    /** As if the time for the next attempt, or the end of a claim, had come. */
    private void due(String tenant, Document receipt) { set(tenant, receipt, Map.of("next_attempt", "2026-01-01T00:00:00+07:00")); }

    private JsonNode told(Document receipt) {
        return service.issued.stream().filter(i -> i.receipt().equals(receipt.name())).findFirst().orElseThrow().request();
    }

    // --- Providers ---

    private static RequestSpecification in(String tenant) { return given().header("X-Astra-Tenant", tenant).contentType("application/json"); }

    /** A provider that answers at once. */
    private byte[] vietnam(String id) {
        try {
            Path dir = Path.of("src/test/resources/retail-invoice-plugin");
            String manifest = Files.readString(dir.resolve("astra-app.yaml")).replace("http://partner-sandbox:8090", service.url())
                    .replace("id: test.retail-vn", "id: " + id).replace("timeout: 3s", "timeout: 1500ms");
            return TestPlugins.jar(manifest, Map.of("vn.einvoice.retail.RetailEInvoiceVn", Files.readString(dir.resolve("RetailEInvoiceVn.java.txt"))));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A provider of another country. {@code remembers}: it keeps its answers in memory instead of relying on the service. */
    private byte[] singapore(boolean remembers) {
        String manifest = """
                id: test.retail-sg
                version: 1.0.0
                tier: isolated-jvm
                entrypoint: test.sg.Provider
                spi: io.astra.spi.integration.RetailInvoiceProvider
                capabilities: { network: [ "%s" ] }
                runtime: { timeout: 1500ms, max-concurrency: 16 }
                """.formatted(service.url());
        return TestPlugins.jar(manifest, Map.of("test.sg.Provider", """
                package test.sg;
                import io.astra.spi.app.*;
                import io.astra.spi.i18n.*;
                import io.astra.spi.integration.*;
                import java.time.OffsetDateTime;
                import java.util.Map;
                import java.util.concurrent.ConcurrentHashMap;
                public class Provider implements RetailInvoiceProvider, AstraPlugin {
                    private static final Map<String, Invoice> MADE = new ConcurrentHashMap<>();
                    private PluginContext ctx;
                    public void start(PluginContext ctx) { this.ctx = ctx; }
                    public String country() { return "SG"; }
                    public Invoice issue(Receipt r) { return %s ? MADE.computeIfAbsent(r.id(), k -> ask(r)) : ask(r); }
                    public Invoice correct(Receipt r, Original o) { return issue(r); }
                    private Invoice ask(Receipt r) {
                        if (!r.currency().equals("SGD")) throw new InvalidArgumentException(Message.text("only SGD"));
                        Line l = r.lines().getFirst();
                        PartnerHttp.Response a = ctx.http().postJson("%s/sg", "{\\"receipt\\":\\"" + r.id() + "\\",\\"trial\\":" + r.trial() + ",\\"cents\\":" + r.total()
                            + ",\\"gst\\":" + r.tax() + ",\\"rate\\":" + l.taxRate() + ",\\"unit_cents\\":" + l.unitPrice() + "}");
                        String number = a.body().replaceAll(".*\\"number\\":\\"([^\\"]*).*", "$1");
                        return new Invoice(Status.ISSUED, null, number, null, null, OffsetDateTime.parse("2026-12-25T10:00:00+08:00"));
                    }
                }
                """.formatted(remembers, service.url())));
    }

    /** A provider whose service issues in the background. It passes on what the platform tells it about earlier calls. */
    private byte[] background() {
        String manifest = """
                id: test.retail-later
                version: 1.0.0
                tier: isolated-jvm
                entrypoint: test.later.Provider
                spi: io.astra.spi.integration.RetailInvoiceProvider
                capabilities: { network: [ "%s" ] }
                runtime: { timeout: 1500ms, max-concurrency: 16 }
                """.formatted(service.url());
        return TestPlugins.jar(manifest, Map.of("test.later.Provider", """
                package test.later;
                import io.astra.spi.app.*;
                import io.astra.spi.i18n.*;
                import io.astra.spi.integration.*;
                import java.time.OffsetDateTime;
                import java.util.Map;
                public class Provider implements RetailInvoiceProvider, AstraPlugin {
                    private PartnerHttp http;
                    public void start(PluginContext ctx) { http = ctx.http(); }
                    public String country() { return "VN"; }
                    public Invoice issue(Receipt r) { return ask(r, "issue", "-"); }
                    public Invoice correct(Receipt r, Original o) { return ask(r, "correct", "-"); }
                    public Invoice resume(Receipt r, Original o, Earlier e) { return ask(r, "resume", e.tracking() + (e.unanswered() == null ? "" : " lost")); }
                    private Invoice ask(Receipt r, String call, String earlier) {
                        PartnerHttp.Response a = http.postJson("%s/later", "{\\"receipt\\":\\"" + r.id() + "\\",\\"trial\\":" + r.trial() + ",\\"call\\":\\"" + call
                            + "\\",\\"tracking\\":\\"" + earlier + "\\"}", Map.of("Authorization", "Bearer x"));
                        if (a.status() == 503) throw new RetryLaterException(Message.text("closed for a moment"), 1);
                        if (a.status() == 202) return Invoice.processing(a.body().replaceAll(".*\\"tracking\\":\\"([^\\"]*).*", "$1"), new Remark("test.retail-later.queue", "it is in the queue"));
                        String number = a.body().replaceAll(".*\\"number\\":\\"([^\\"]*).*", "$1");
                        return new Invoice(Status.ISSUED, null, number, null, null, OffsetDateTime.parse("2026-12-25T10:00:00+07:00"), null, new Remark("test.retail-later.look", "look at line 1"));
                    }
                }
                """.formatted(service.url())));
    }

    private static ValidatableResponse approve(String tenant, byte[] jar) {
        String name = in(tenant).body("{\"slot\":\"einvoice.retail\",\"tier\":\"isolated-jvm\",\"artifact\":\"" + Base64.getEncoder().encodeToString(jar) + "\"}")
                .post("/api/doc/AppRelease").then().statusCode(201).extract().path("name");
        return in(tenant).post("/api/doc/AppRelease/" + name + "/submit").then();
    }

    private void vietnamIsLive(String tenant) {
        approve(tenant, vietnam("test.retail-vn")).statusCode(200).body("data.stage", equalTo("Live")).body("data.self_test", containsString("each gave one invoice (VN)"));
    }

    // --- Exactly one ---

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-later/admin")
    void withoutAProviderSalesGoOnAndAreInvoicedOnceThereIsOne() {
        String t = "inv-later";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        Document sale = latte(t, shift);
        assertEquals("Pending", status(t, sale));
        jobs.runFor(t);
        assertEquals("Pending (no provider)", status(t, sale));
        assertEquals(sale.getString("printed_number"), invoice(t, sale).getString("receipt_number"));

        vietnamIsLive(t);
        assertEquals(List.of(), service.issued);   // trials only
        assertEquals(3, service.trials.size());
        jobs.runFor(t);
        Document invoice = invoice(t, sale);
        assertEquals("Issued", invoice.getString("status"));
        assertEquals("S1 " + service.issued.getFirst().number(), invoice.getString("series") + " " + invoice.getString("number"));
        assertEquals("L-" + invoice.getString("number"), invoice.getString("lookup_code"));
        assertEquals("test.retail-vn@1.0.0", invoice.getString("provider"));
        jobs.runFor(t);
        assertEquals(1, service.asked.size());
    }

    /** What a device sends that lost every answer: before the invoice is made, and again after it. */
    @Test
    @TestSecurity(user = AN, roles = "/tenants/inv-thrice/admin")
    void aSaleSentThreeTimesIsOneReceiptOneStockMovementAndOneInvoice() throws Exception {
        String t = "inv-thrice";
        shop(t, "VND", "Deduction");
        TenantContext.run(t, () -> store.update("Item", "LATTE", Map.of("stocked", true)).orElseThrow());
        vietnamIsLive(t);
        String shift = shift(t, "K1", AN);
        Map<String, Object> sale = TenantContext.call(t, () -> receipt(shift));
        sale.putAll(Map.of("lines", List.of(Map.of("item", "LATTE", "quantity", 2, "unit_price", 54_000, "net", 108_000, "tax_rate", 8, "tax", 8_000)), "total", 108_000,
                "payments", List.of(Map.of("method", "Cash", "amount", 108_000))));
        String id = (String) sale.get("receipt_id");
        for (int status : new int[] {201, 200, 200}) {
            in(t).header("Idempotency-Key", id).body(json.writeValueAsString(sale)).post("/api/doc/PosSale?submit=true").then().statusCode(status).body("name", equalTo(id));
            jobs.runFor(t);
        }
        TenantContext.run(t, () -> {
            for (String doctype : List.of("PosSale", "PosSaleCost", "PosInvoice")) assertEquals(1, store.find(doctype, Map.of(), 10).size(), doctype);
            assertEquals(1, stock.entries(null, null, null, 10).size());
            assertEquals(0, new BigDecimal("-2").compareTo(stock.balance("LATTE", "W1").qty()));
            assertEquals("Issued", store.get("PosInvoice", id).orElseThrow().getString("status"));
        });
        assertEquals(List.of(id), service.asked);
        assertEquals(1, service.issued.size());
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-timeout/admin")
    void aProviderThatTimesOutAfterIssuingMakesNoSecondInvoice() {
        String t = "inv-timeout";
        shop(t, "VND", "Deduction");
        vietnamIsLive(t);
        Document sale = latte(t, shift(t, "K1", AN));
        service.slow.put(sale.name(), 2500);
        jobs.runFor(t);
        Document waiting = invoice(t, sale);
        assertEquals("Pending", waiting.getString("status"));
        assertNull(waiting.getString("number"));
        assertTrue(waiting.getString("reason").contains("test.retail-vn@1.0.0"), waiting.getString("reason"));   // the call or its request ran out of time
        assertEquals(1, service.issued.size());
        // An invoice for the buyer of that moment may exist, so the buyer stays.
        assertEquals("pos.invoice.may-exist", assertThrows(DocValidationException.class,
                () -> TenantContext.run(t, () -> store.update("PosInvoice", sale.name(), Map.of("buyer_name", "Bình")))).messages().getFirst().code());

        jobs.runFor(t);
        assertEquals(1, service.asked.size());   // not before its pause is over
        due(t, sale);
        jobs.runFor(t);
        assertEquals("Issued", status(t, sale));
        assertEquals(service.issued.getFirst().number(), invoice(t, sale).getString("number"));
        assertEquals(2, service.asked.size());
        assertEquals(1, service.issued.size());
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-background/admin")
    void aServiceThatIssuesInTheBackgroundIsAskedHowFarItIs() {
        String t = "inv-background";
        shop(t, "VND", "Direct");
        service.background = true;
        approve(t, background()).statusCode(200).body("data.stage", equalTo("Live"));
        Document sale = latte(t, shift(t, "K1", AN));
        String tracking = "T-" + sale.name().substring(0, 4);
        jobs.runFor(t);
        Document waiting = invoice(t, sale);
        assertEquals("test.retail-later.queue true false", waiting.getString("reason_code") + " " + waiting.getString("open") + " " + waiting.getString("to_check"));
        assertEquals("Pending it is in the queue " + tracking + " null", waiting.getString("status") + " " + waiting.getString("reason") + " " + waiting.getString("tracking") + " "
                + waiting.getString("asked_at"));

        // This time the answer is lost, which the next call is told together with the tracking that is still known.
        due(t, sale);
        service.slow.put(sale.name(), 2500);
        service.finished.add(sale.name());
        jobs.runFor(t);
        Document lost = invoice(t, sale);
        assertEquals("Pending " + tracking, lost.getString("status") + " " + lost.getString("tracking"));
        assertTrue(lost.getString("asked_at") != null);

        // One that sent nothing changes nothing of what is known, and is no mistake of the plugin.
        due(t, sale);
        service.down = true;
        jobs.runFor(t);
        Document same = invoice(t, sale);
        assertTrue(same.getString("reason").contains("closed for a moment"), same.getString("reason"));
        assertEquals(List.of(lost.getString("attempts"), tracking, lost.getString("asked_at")), List.of(same.getString("attempts"), same.getString("tracking"), same.getString("asked_at")));

        service.down = false;
        due(t, sale);
        jobs.runFor(t);
        Document issued = invoice(t, sale);
        assertEquals("Issued look at line 1 null null", issued.getString("status") + " " + issued.getString("reason") + " " + issued.getString("tracking") + " " + issued.getString("asked_at"));
        assertEquals(List.of("issue - Bearer x", "resume " + tracking + " Bearer x", "resume " + tracking + " lost Bearer x"), service.earlier);
        // It was issued with something to look at, which the accountant finds.
        in(t).get("/api/doc/PosInvoice?to_check=true").then().body("name", contains(sale.name())).body("data.reason_code", contains("test.retail-later.look")).body("data.open", contains(false));
        assertEquals(1, service.issued.size());
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-crash/admin")
    void theInvoiceOfAPodThatDiedIsTakenOverWhenItsClaimRunsOut() {
        String t = "inv-crash";
        shop(t, "VND", "Deduction");
        vietnamIsLive(t);
        Document sale = latte(t, shift(t, "K1", AN));
        // What a pod leaves behind that died after the service had answered.
        String number = service.issue(sale.name(), json.createObjectNode()).number();
        String soon = TenantContext.call(t, () -> clock.now().plusMinutes(1)).toOffsetDateTime().toString();
        set(t, sale, Map.of("status", "Issuing", "attempts", 1, "provider", "test.retail-vn@1.0.0", "next_attempt", soon));
        jobs.runFor(t);
        assertEquals("Issuing", status(t, sale));
        assertEquals(List.of(), service.asked);
        due(t, sale);
        jobs.runFor(t);
        assertEquals("Issued", status(t, sale));
        assertEquals(number, invoice(t, sale).getString("number"));
        assertEquals(1, service.issued.size());
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-pods/admin")
    void podsThatWorkAtOnceAskOnceForEachReceipt() throws Exception {
        String t = "inv-pods";
        shop(t, "VND", "Deduction");
        vietnamIsLive(t);
        String shift = shift(t, "K1", AN);
        List<Document> sales = IntStream.range(0, 15).mapToObj(i -> latte(t, shift)).toList();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pods = Executors.newFixedThreadPool(4)) {
            List<Future<?>> runs = IntStream.range(0, 4).<Future<?>>mapToObj(i -> pods.submit(() -> {
                start.await();
                jobs.runFor(t);
                return null;
            })).toList();
            start.countDown();
            for (Future<?> run : runs) run.get(60, TimeUnit.SECONDS);
        }
        for (Document sale : sales) assertEquals("Issued", status(t, sale));
        assertEquals(15, service.asked.size(), service.asked.toString());
        assertEquals(new HashSet<>(service.asked), new HashSet<>(sales.stream().map(Document::name).toList()));
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-late/admin")
    void aPodThatAnswersAfterItsClaimRanOutWritesNothing() throws Exception {
        String t = "inv-late";
        shop(t, "VND", "Deduction");
        vietnamIsLive(t);
        Document sale = latte(t, shift(t, "K1", AN));
        service.slow.put(sale.name(), 1000);
        try (ExecutorService pod = Executors.newSingleThreadExecutor()) {
            Future<?> slow = pod.submit(() -> jobs.runFor(t));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (service.asked.isEmpty() && System.nanoTime() < until) Thread.sleep(10);
            due(t, sale);
            jobs.runFor(t);
            Document taken = invoice(t, sale);
            assertEquals("Issued", taken.getString("status"));
            slow.get(30, TimeUnit.SECONDS);
            assertEquals(taken.version(), invoice(t, sale).version());
        }
        assertEquals(2, service.asked.size());
        assertEquals(1, service.issued.size());
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-selftest/admin")
    void aProviderThatIssuesAgainWhenAskedAgainCannotBeApproved() {
        String t = "inv-selftest";
        shop(t, "SGD", "Deduction");
        service.forgetful = true;
        approve(t, singapore(false)).statusCode(422).body("details.code", contains("pos.invoice.trial-second-invoice"));
        // Remembering in memory does not help: another pod remembers nothing.
        approve(t, singapore(true)).statusCode(422).body("details.code", contains("pos.invoice.trial-second-invoice"));
        service.down = true;
        approve(t, vietnam("test.retail-vn")).statusCode(422).body("details.code", contains("release.plugin.trial-failed"));   // VND only
        assertEquals(List.of(), service.issued);
        Document sale = sell(t, shift(t, "K1", AN), Map.of(), "LATTE 1 4.50 9 0.37");
        jobs.runFor(t);
        assertEquals("Pending (no provider)", status(t, sale));
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-switch/admin")
    void anInvoiceThatMayExistAtOneProviderIsNotAskedForAtAnother() {
        String t = "inv-switch";
        shop(t, "VND", "Deduction");
        vietnamIsLive(t);
        Document sale = latte(t, shift(t, "K1", AN));
        service.slow.put(sale.name(), 2500);
        jobs.runFor(t);
        approve(t, vietnam("other-einvoice-vn")).statusCode(200);   // on this pod at once, as a canary
        staysUnderWayForAWhile(t, sale);
        assertEquals(1, service.asked.size());
        jobs.runFor(t);
        assertEquals("Unclear pos.invoice.other-provider", status(t, sale) + " " + invoice(t, sale).getString("reason_code"));
        assertTrue(invoice(t, sale).getString("reason").contains("test.retail-vn@1.0.0"), invoice(t, sale).getString("reason"));
        int version = invoice(t, sale).version();
        jobs.runFor(t);
        assertEquals(version, invoice(t, sale).version());
        assertEquals(1, service.asked.size());
        String url = "/api/doc/PosInvoice/" + sale.name();
        in(t).body("{}").put(url).then().statusCode(422).body("details.code", contains("pos.invoice.release-needed"));
        in(t).body("{\"resend_reason\":\"not in their portal\"}").put(url).then().statusCode(200).body("data.status", equalTo("Pending"));   // a person has looked
        jobs.runFor(t);
        assertEquals("other-einvoice-vn@1.0.0 Issued", invoice(t, sale).getString("provider") + " " + status(t, sale));
    }

    // --- Returns ---

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-return/admin")
    void returnsCorrectTheInvoiceOneAfterTheOtherOnceItExists() {
        String t = "inv-return";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        Document sale = sell(t, shift, Map.of("buyer_name", "An", "buyer_tax_code", "123"), "LATTE 3 54000 8 12000");
        List<Document> returns = IntStream.range(0, 3).mapToObj(i -> giveBack(t, shift, sale, 1, 54_000)).toList();
        assertEquals(List.of("1", "2", "3"), returns.stream().map(r -> invoice(t, r).getString("correction")).toList());
        vietnamIsLive(t);
        for (int i = 0; i < 3; i++) {
            jobs.runFor(t);
            for (Document r : returns) due(t, r);
        }
        assertEquals("Refused", status(t, sale));   // the tax code of the buyer
        for (Document r : returns) assertEquals("Pending 0", status(t, r) + " " + invoice(t, r).getString("attempts"));
        assertEquals(List.of(sale.name()), service.asked);
        jobs.runFor(t);   // they wait again, each for its pause

        TenantContext.run(t, () -> store.update("PosInvoice", sale.name(), Map.of("buyer_tax_code", "0312345678")).orElseThrow());
        for (int i = 0; i < 4; i++) jobs.runFor(t);   // each wakes the next
        assertEquals(List.of(sale.name(), sale.name(), returns.get(0).name(), returns.get(1).name(), returns.get(2).name()), service.asked);
        for (int i = 0; i < 3; i++) {
            Document r = returns.get(i);
            assertEquals("Issued", status(t, r));
            assertEquals(invoice(t, sale).getString("number") + " " + (i + 1), told(r).at("/original/number").asText() + " " + told(r).at("/original/correction").asText());
            assertEquals("-54000 -4000 0312345678", told(r).path("total").asText() + " " + told(r).path("vat").asText() + " " + told(r).at("/buyer/tax_code").asText());
        }
        assertEquals("pos.invoice.not-now", assertThrows(DocValidationException.class,
                () -> TenantContext.run(t, () -> store.update("PosInvoice", sale.name(), Map.of("buyer_name", "x")))).messages().getFirst().code());
    }

    // --- Refusals and failures ---

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-refused/store-manager")
    void aRefusalSaysWhyAndIsTriedAgainAfterACorrectionWhileTheOthersGoOn() {
        String t = "inv-refused";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        Document wrong = sell(t, shift, Map.of("buyer_name", "Công ty An", "buyer_tax_code", " 123 ", "buyer_email", "an@example.com"), "LATTE 1 54000 8 4000");
        Document broken = latte(t, shift);
        Document good = latte(t, shift);
        service.broken.add(broken.name());
        TenantContext.run(t, () -> {   // approved by somebody else
            String jar = Base64.getEncoder().encodeToString(vietnam("test.retail-vn"));
            store.submit("AppRelease", store.insert("AppRelease", Map.of("slot", "einvoice.retail", "tier", "isolated-jvm", "artifact", jar), "u-admin").name()).orElseThrow();
        });
        jobs.runFor(t);
        assertEquals("Issued", status(t, good));
        assertEquals("Pending", status(t, broken));
        String url = "/api/doc/PosInvoice/" + wrong.name();
        in(t).get(url).then().body("data.status", equalTo("Refused")).body("data.reason", containsString("tax code of the buyer"));
        int asked = service.asked.size();
        jobs.runFor(t);
        assertEquals(asked, service.asked.size());   // nothing has changed

        in(t).body("{\"status\":\"Issued\"}").put(url).then().statusCode(422);
        in(t).body("{\"receipt\":\"" + good.name() + "\"}").put(url).then().statusCode(422).body("details.code", contains("pos.invoice.receipt-fixed"));
        in(t).body("{\"buyer_tax_code\":\"0312345678\"}").put(url).then().statusCode(200).body("data.status", equalTo("Pending"));
        jobs.runFor(t);
        in(t).get(url).then().body("data.status", equalTo("Issued"));
        assertEquals("{\"name\":\"Công ty An\",\"tax_code\":\"0312345678\",\"address\":null,\"email\":\"an@example.com\"}", told(wrong).path("buyer").toString());
        assertEquals("123", TenantContext.call(t, () -> store.get("PosSale", wrong.name())).orElseThrow().getString("buyer_tax_code").strip());   // the receipt stays
        due(t, broken);
        service.broken.clear();
        jobs.runFor(t);
        assertEquals("Issued", status(t, broken));
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-down/admin")
    void anUnreachableProviderIsAskedLessAndLessOften() {
        String t = "inv-down";
        shop(t, "VND", "Deduction");
        vietnamIsLive(t);
        Document sale = latte(t, shift(t, "K1", AN));
        service.down = true;
        List<Long> pauses = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            due(t, sale);
            jobs.runFor(t);
            Document d = invoice(t, sale);
            assertEquals("Pending " + (i + 1), d.getString("status") + " " + d.getString("attempts"));
            pauses.add(java.time.Duration.between(d.modifiedAt(), OffsetDateTime.parse(d.getString("next_attempt")).toInstant()).toSeconds());
        }
        for (int i = 0; i < 3; i++) assertTrue(Math.abs(pauses.get(i) - (10L << i)) <= 2, pauses.toString());
    }

    private void approvedBySomebodyElse(String tenant, byte[] jar) {
        TenantContext.run(tenant, () -> store.submit("AppRelease", store.insert("AppRelease", Map.of("slot", "einvoice.retail", "tier", "isolated-jvm",
                "artifact", Base64.getEncoder().encodeToString(jar)), "u-admin").name()).orElseThrow());
    }

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-books/accountant")
    void anAccountantFindsWhatHasNoInvoiceByReasonAndDecidesOnTheDate() {
        String t = "inv-books";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        approvedBySomebodyElse(t, vietnam("test.retail-vn"));
        Document refused = sell(t, shift, Map.of("buyer_tax_code", "123"), "LATTE 1 54000 8 4000");
        Document waiting = latte(t, shift);
        service.broken.add(waiting.name());
        Document fine = latte(t, shift);
        jobs.runFor(t);
        String url = "/api/doc/PosInvoice";
        in(t).get(url + "?open=true").then().statusCode(200).body("name", containsInAnyOrder(refused.name(), waiting.name()));
        in(t).get(url + "?open=true&reason_code=test.retail-vn.refused").then().body("name", contains(refused.name()));
        in(t).get(url + "?open=true&reason_code=test.retail-vn.sandbox-failed").then().body("name", contains(waiting.name()));
        in(t).get(url + "?open=false").then().body("name", contains(fine.name()));

        LocalDate today = TenantContext.call(t, () -> clock.today());
        String its = url + "/" + refused.name();
        for (LocalDate wrong : List.of(today.minusDays(1), today.plusDays(1))) {   // before the sale, and not yet
            in(t).body("{\"invoice_date\":\"" + wrong + "\"}").put(its).then().statusCode(422).body("details.code", contains("pos.invoice.date-out-of-range"));
        }
        in(t).body("{\"invoice_date\":\"" + today + "\"}").put(url + "/" + waiting.name()).then().statusCode(422).body("details.code", contains("pos.invoice.may-exist"));
        in(t).body("{\"invoice_date\":\"" + today + "\",\"buyer_tax_code\":\"\"}").put(its).then().statusCode(200);
        jobs.runFor(t);
        assertEquals("Issued", status(t, refused));
        assertEquals(today.toString(), told(refused).path("invoice_date").asText());
        assertTrue(told(fine).path("invoice_date").isNull());
    }

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-release/accountant")
    void anInvoiceThatMayExistIsSentAgainOnceAnAccountantSaysWhy() {
        String t = "inv-release";
        shop(t, "VND", "Deduction");
        service.background = true;
        approvedBySomebodyElse(t, background());
        Document sale = latte(t, shift(t, "K1", AN));
        String url = "/api/doc/PosInvoice/" + sale.name();
        in(t).body("{\"resend_reason\":\"no need\"}").put(url).then().statusCode(422).body("details.code", contains("pos.invoice.nothing-to-release"));
        for (String why : List.of("SePay ticket 1", "SePay ticket 2")) {
            jobs.runFor(t);
            assertEquals("Pending 1", said(t, sale, "status", "attempts"));
            set(t, sale, Map.of("status", "Unclear"));   // while it is under way nobody may
            in(t).body("{\"resend_reason\":\"" + why + "\"}").put(url).then().statusCode(200).body("data.status", equalTo("Pending")).body("data.attempts", equalTo(0))
                    .body("data.tracking", nullValue()).body("data.resend_reason", nullValue());
        }
        assertEquals(List.of("issue - Bearer x", "issue - Bearer x"), service.earlier);   // as if for the first time
        in(t).get(url).then().body("data.releases.reason", contains("SePay ticket 1", "SePay ticket 2")).body("data.releases.released_by", contains(BINH, BINH))
                .body("data.releases.released_at", everyItem(notNullValue()));
        in(t).body("{\"releases\":[]}").put(url).then().statusCode(422);
        service.finished.add(sale.name());
        jobs.runFor(t);
        assertEquals("Issued", status(t, sale));
        in(t).body("{\"resend_reason\":\"again\"}").put(url).then().statusCode(422).body("details.code", contains("pos.invoice.not-now"));
    }

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-under-way/accountant")
    void nobodyDecidesAnythingWhileARequestIsUnderWay() {
        String t = "inv-under-way";
        shop(t, "VND", "Deduction");
        service.background = true;
        approvedBySomebodyElse(t, background());
        Document sale = latte(t, shift(t, "K1", AN));
        String url = "/api/doc/PosInvoice/" + sale.name();
        String record = "{\"record_series\":\"1C26TSE\",\"record_number\":\"5\",\"record_reason\":\"made in the portal\"}";
        jobs.runFor(t);
        Map<String, Object> unanswered = new HashMap<>(Map.of("asked_at", TenantContext.call(t, () -> clock.now()).toOffsetDateTime().toString()));
        unanswered.put("tracking", null);
        for (Map<String, Object> known : List.<Map<String, Object>>of(Map.of(), unanswered)) {
            set(t, sale, known);
            int version = invoice(t, sale).version();
            for (String decision : List.of("{\"resend_reason\":\"no answer yet\"}", record)) {
                in(t).body(decision).put(url).then().statusCode(422).body("details.code", contains("pos.invoice.under-way"));
            }
            assertEquals(version, invoice(t, sale).version());
        }
        due(t, sale);
        jobs.runFor(t);
        assertEquals("Pending", status(t, sale));

        // That cannot go on for ever, or nobody could ever do anything.
        set(t, sale, Map.of("first_asked", TenantContext.call(t, () -> clock.now().minusHours(25)).toOffsetDateTime().toString(), "next_attempt", "2026-01-01T00:00:00+07:00"));
        jobs.runFor(t);
        assertEquals("Unclear pos.invoice.too-long", said(t, sale, "status", "reason_code"));
        assertTrue(invoice(t, sale).getString("reason").contains("it is in the queue"), invoice(t, sale).getString("reason"));
        in(t).body(record).put(url).then().statusCode(200).body("data.status", equalTo("Issued"));
        assertEquals(1, service.earlier.stream().filter(e -> e.startsWith("issue")).count());
    }

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-gone/accountant")
    void whatAFormerProviderMayHaveIssuedIsLeftToAPersonWhenThereIsNoProvider() {
        String t = "inv-gone";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        Document asked = latte(t, shift);
        Document claimed = latte(t, shift);
        Document untouched = latte(t, shift);
        OffsetDateTime now = TenantContext.call(t, () -> clock.now()).toOffsetDateTime();
        // The service may still be working on it, so nobody may have it sent again yet.
        for (int minutes : List.of(-1, 1, 128)) {
            set(t, asked, Map.of("attempts", 1, "provider", "former@1.0.0", "next_attempt", now.minusMinutes(minutes).toString()));
            set(t, claimed, Map.of("status", "Issuing", "attempts", 1, "provider", "former@1.0.0", "next_attempt", now.minusMinutes(minutes).toString()));
            jobs.runFor(t);
            assertEquals("Pending Issuing", status(t, asked) + " " + status(t, claimed));
            in(t).body("{\"resend_reason\":\"x\"}").put("/api/doc/PosInvoice/" + asked.name()).then().statusCode(422).body("details.code", contains("pos.invoice.under-way"));
        }
        for (Document d : List.of(asked, claimed)) set(t, d, Map.of("next_attempt", now.minusMinutes(131).toString()));
        jobs.runFor(t);
        for (Document d : List.of(asked, claimed)) assertEquals("Unclear pos.invoice.provider-gone", said(t, d, "status", "reason_code"));
        assertEquals("Pending (no provider)", status(t, untouched));
    }

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-resend/accountant")
    void aRefusalSaysNothingAboutAnEarlierRequestThatMayHaveMadeAnInvoice() {
        String t = "inv-resend";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        approvedBySomebodyElse(t, vietnam("test.retail-vn"));
        Document ordered = sell(t, shift, Map.of("buyer_name", "Công ty An", "buyer_tax_code", "123"), "LATTE 1 54000 8 4000");
        Document unanswered = sell(t, shift, Map.of("buyer_tax_code", "123"), "LATTE 1 54000 8 4000");
        Document plain = sell(t, shift, Map.of("buyer_tax_code", "123"), "LATTE 1 54000 8 4000");
        String now = TenantContext.call(t, () -> clock.now()).toOffsetDateTime().toString();
        set(t, ordered, Map.of("status", "Unclear", "attempts", 1, "provider", "test.retail-vn@1.0.0"));
        set(t, unanswered, Map.of("attempts", 1, "provider", "test.retail-vn@1.0.0", "asked_at", now));
        String url = "/api/doc/PosInvoice/" + ordered.name();
        in(t).body("{\"resend_reason\":\"not in the portal\"}").put(url).then().statusCode(200).body("data.status", equalTo("Pending")).body("data.may_exist", equalTo(true));
        in(t).body("{\"buyer_name\":\"x\"}").put(url).then().statusCode(422).body("details.code", contains("pos.invoice.may-exist"));
        LocalDate today = TenantContext.call(t, () -> clock.today());
        String day = "{\"business_date\":\"" + today + "\",\"invoice_date\":\"" + today + "\",\"note\":\"x\"}";
        String waiting = in(t).body(day).post("/api/doc/PosInvoiceDate").then().statusCode(201).extract().path("name");
        in(t).post("/api/doc/PosInvoiceDate/" + waiting + "/submit").then().statusCode(200).body("data.changed", equalTo(1)).body("data.left_out", equalTo(2));
        jobs.runFor(t);
        assertEquals("Refused 0 false", said(t, plain, "status", "attempts", "may_exist"));
        for (Document d : List.of(ordered, unanswered)) {
            assertEquals("Unclear 0 true pos.invoice.resend-refused", said(t, d, "status", "attempts", "may_exist", "reason_code"));
            assertTrue(invoice(t, d).getString("reason").contains("tax code of the buyer"), invoice(t, d).getString("reason"));
            assertTrue(invoice(t, d).getString("reason").contains("Nobody looks for that one"), invoice(t, d).getString("reason"));
        }
        // Asking would send, so not even a new version of the plugin does; it tries only the one that was simply refused.
        int asked = service.asked.size();
        due(t, ordered);
        due(t, unanswered);
        jobs.runFor(t);
        assertEquals(asked, service.asked.size());
        approvedBySomebodyElse(t, vietnam("other-einvoice-vn"));
        jobs.runFor(t);
        assertEquals(List.of(plain.name()), service.asked.subList(asked, service.asked.size()));

        for (String change : List.of("{\"buyer_tax_code\":\"0312345678\"}", "{\"invoice_date\":\"" + today + "\"}")) {
            in(t).body(change).put(url).then().statusCode(422).body("details.code", contains("pos.invoice.may-exist"));
        }
        in(t).body("{}").put(url).then().statusCode(422).body("details.code", contains("pos.invoice.release-needed"));
        String refused = in(t).body(day).post("/api/doc/PosInvoiceDate").then().statusCode(201).extract().path("name");
        in(t).post("/api/doc/PosInvoiceDate/" + refused + "/submit").then().statusCode(200).body("data.changed", equalTo(1)).body("data.left_out", equalTo(2));

        in(t).body("{\"resend_reason\":\"still not there\",\"buyer_tax_code\":\"0312345678\"}").put(url).then().statusCode(200);
        jobs.runFor(t);
        assertEquals("Issued false 2", said(t, ordered, "status", "may_exist") + " " + invoice(t, ordered).rows("releases").size());
    }

    @Test
    @TestSecurity(user = "u-both", roles = {"/tenants/inv-keeper/store-manager", "/tenants/inv-both/accountant", "/tenants/inv-both/release-bot"})
    void neitherAStoreManagerNorAnAiMayReleaseAnInvoiceOrDecideOnItsDate() {
        for (String t : List.of("inv-keeper", "inv-both")) {   // an AI token is refused whatever other role it has
            shop(t, "VND", "Deduction");
            service.background = true;
            approvedBySomebodyElse(t, background());
            String shift = shift(t, "K1", AN);
            Document sale = latte(t, shift);
            jobs.runFor(t);
            Document untouched = latte(t, shift);
            in(t).body("{\"resend_reason\":\"please\"}").put("/api/doc/PosInvoice/" + sale.name()).then().statusCode(403);
            in(t).body("{\"invoice_date\":\"" + TenantContext.call(t, () -> clock.today()) + "\"}").put("/api/doc/PosInvoice/" + untouched.name()).then().statusCode(403);
            in(t).body("{\"record_series\":\"S\",\"record_number\":\"1\",\"record_reason\":\"x\"}").put("/api/doc/PosInvoice/" + sale.name()).then().statusCode(403);
            String day = "{\"business_date\":\"" + TenantContext.call(t, () -> clock.today()) + "\",\"invoice_date\":\"" + TenantContext.call(t, () -> clock.today()) + "\",\"note\":\"x\"}";
            if (t.equals("inv-keeper")) in(t).body(day).post("/api/doc/PosInvoiceDate").then().statusCode(403);
            else in(t).post("/api/doc/PosInvoiceDate/" + in(t).body(day).post("/api/doc/PosInvoiceDate").then().statusCode(201).extract().path("name") + "/submit").then().statusCode(403);
            set(t, untouched, Map.of("status", "Issued (test)", "environment", "Test"));   // whether a real one follows is as much a matter of the books
            in(t).body("{}").put("/api/doc/PosInvoice/" + untouched.name()).then().statusCode(403);
            assertEquals("1", invoice(t, sale).getString("attempts"));
        }
    }

    // --- An account of its own at the partner ---

    private static void enter(String tenant, String name, String value) {
        try {
            Files.createDirectories(SETTINGS);
            Path file = SETTINGS.resolve(tenant + ".retail-einvoice-sepay." + name);
            if (value == null) Files.deleteIfExists(file);
            else Files.writeString(file, value);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void forget(String tenant) {
        for (String name : List.of("environment", "sandbox-client-id", "sandbox-client-secret", "production-client-id", "production-client-secret")) enter(tenant, name, null);
    }

    /** A shop with an access to each environment and none chosen. The clients are called {@code <tenant>-sandbox} and {@code <tenant>-production}. */
    private void sepayIsLive(String tenant, FakeSepay sepay) {
        for (String environment : List.of("sandbox", "production")) {
            String client = tenant + "-" + environment;
            sepay.shops.put(client, "secret-of-" + client);
            enter(tenant, environment + "-client-id", client);
            enter(tenant, environment + "-client-secret", "secret-of-" + client);
        }
        approvedBySomebodyElse(tenant, sepay(sepay));
        sepay.sent.clear();
    }

    /** As often as it takes, with all pauses over. */
    private void settle(String tenant, List<Document> receipts) {
        for (int i = 0; i < 40; i++) {
            List<Document> open = receipts.stream().filter(r -> !status(tenant, r).startsWith("Issued")).toList();
            if (open.isEmpty()) return;
            open.forEach(r -> due(tenant, r));
            jobs.runFor(tenant);
        }
        receipts.forEach(r -> assertEquals("Issued", status(tenant, r), () -> invoice(tenant, r).getString("reason")));
    }

    private String said(String tenant, Document receipt, String... fields) {
        Document d = invoice(tenant, receipt);
        return String.join(" ", java.util.Arrays.stream(fields).map(d::getString).map(String::valueOf).toList());
    }

    /** The plugin as it is delivered, pointed at another address and less patient with it. */
    private static byte[] sepay(FakeSepay at) { return sepay(at, "1.0.0"); }

    private static byte[] sepay(FakeSepay at, String version) {
        Path dir = PLUGINS.resolve("retail-einvoice-sepay/src/main");
        try {
            Map<String, String> sources = new HashMap<>();
            for (String c : List.of("SepayEInvoice", "SepayAccess", "Json")) sources.put("vn.sepay.einvoice." + c, Files.readString(dir.resolve("java/vn/sepay/einvoice/" + c + ".java")));
            Map<String, String> files = new HashMap<>();
            for (String f : List.of("messages.properties", "messages_vi.properties")) files.put("META-INF/astra/i18n/" + f, Files.readString(dir.resolve("resources/META-INF/astra/i18n/" + f)));
            return TestPlugins.jar(Files.readString(dir.resolve("resources/META-INF/astra-app.yaml")).replaceAll("https://einvoice-api[a-z-]*\\.sepay\\.vn", at.url())
                    .replace("timeout: 15s, http-timeout: 4s", "timeout: 10s, http-timeout: 2s").replace("version: 1.0.0", "version: " + version), sources, files);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    @TestSecurity(user = BOSS, roles = {"/tenants/inv-own-a/admin", "/tenants/inv-own-b/admin", "/tenants/inv-own-c/admin"})
    void everyShopInvoicesWithItsOwnAccountWhichNobodyGetsToSee() {
        String secret = "canary-secret-5d1f";
        List<String> logged = new CopyOnWriteArrayList<>();
        ExtHandler handler = new ExtHandler() {
            @Override protected void doPublish(ExtLogRecord record) {
                java.io.StringWriter all = new java.io.StringWriter();
                if (record.getThrown() != null) record.getThrown().printStackTrace(new java.io.PrintWriter(all));
                logged.add(record.getFormattedMessage() + all);
            }
        };
        org.jboss.logmanager.Logger root = org.jboss.logmanager.LogContext.getLogContext().getLogger("");
        root.addHandler(handler);
        List<String> answers = new ArrayList<>();
        try (FakeSepay sepay = new FakeSepay()) {
            sepay.shops.putAll(Map.of("canary-client-a", secret + "-a", "canary-client-b", secret + "-b"));
            for (String t : List.of("inv-own-a", "inv-own-b", "inv-own-c")) shop(t, "VND", "Deduction");
            for (String shop : List.of("a", "b")) {
                enter("inv-own-" + shop, "sandbox-client-id", "canary-client-" + shop + "\n");
                enter("inv-own-" + shop, "sandbox-client-secret", secret + "-" + shop + "\n");
                enter("inv-own-" + shop, "environment", "production\n");
                enter("inv-own-" + shop, "production-client-id", "canary-client-" + shop + "\n");
                enter("inv-own-" + shop, "production-client-secret", secret + "-" + shop + "\n");
            }
            // Without an account it cannot even be tried out, and the shop sells as before.
            answers.add(approve("inv-own-c", sepay(sepay)).statusCode(422).body("details.code", contains("release.plugin.trial-failed"))
                    .body("details.message", contains(containsString("sandbox-client-id"))).extract().asString());
            Document unserved = latte("inv-own-c", shift("inv-own-c", "K1", AN));
            jobs.runFor("inv-own-c");
            assertEquals("Pending (no provider)", status("inv-own-c", unserved));

            Map<String, Document> sales = new LinkedHashMap<>();
            for (String shop : List.of("a", "b")) {
                String t = "inv-own-" + shop;
                approve(t, sepay(sepay)).statusCode(200).body("data.stage", equalTo("Live"));
                sepay.sent.clear();
                Document sale = latte(t, shift(t, "K1", AN));
                sales.put(shop, sale);
                jobs.runFor(t);
                due(t, sale);
                jobs.runFor(t);
                assertEquals("Issued", status(t, sale), () -> invoice(t, sale).getString("reason"));
                assertEquals(List.of("canary-client-" + shop + " " + sale.name()), sepay.sent);
            }

            // What the shop lacks later on stops the invoices only, and they go on once it is there.
            String t = "inv-own-a";
            String shift = sales.get("a").getString("shift");
            enter(t, "production-client-secret", null);
            Document next = latte(t, shift);
            jobs.runFor(t);
            Document waits = invoice(t, next);
            assertEquals("Pending 0 retail-einvoice-sepay.setting-missing", waits.getString("status") + " " + waits.getString("attempts") + " " + waits.getString("reason_code"));
            enter(t, "production-client-secret", secret + "-wrong");
            due(t, next);
            jobs.runFor(t);
            assertEquals("retail-einvoice-sepay.login-refused", invoice(t, next).getString("reason_code"));
            answers.add(in(t).get("/api/doc/PosInvoice/" + next.name()).then().extract().asString());

            // The quota is a matter of all of them. Nobody has to save each one again.
            enter(t, "production-client-secret", secret + "-a");
            sepay.quotaUsedUp = true;
            due(t, next);
            jobs.runFor(t);
            in(t).get("/api/doc/PosInvoice?open=true&reason_code=retail-einvoice-sepay.quota").then().body("name", contains(next.name())).body("data.status", contains("Pending"));

            answers.add(in(t).get("/api/doc/AppRelease").then().statusCode(200).extract().asString());
            answers.add(in(t).get("/api/doc/PosInvoice").then().statusCode(200).extract().asString());
            for (String call : List.of("{\"name\":\"release_status\",\"arguments\":{}}", "{\"name\":\"search_documents\",\"arguments\":{\"doctype\":\"PosInvoice\"}}",
                    "{\"name\":\"search_documents\",\"arguments\":{\"doctype\":\"AppRelease\"}}")) {
                answers.add(in(t).header("Accept", "application/json, text/event-stream").body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":" + call + "}")
                        .post("/mcp").then().statusCode(200).body("result.isError", not(equalTo(true))).extract().asString());
            }
        } finally {
            root.removeHandler(handler);
            for (String shop : List.of("a", "b")) forget("inv-own-" + shop);
        }
        assertTrue(!logged.isEmpty());
        for (String text : logged) assertTrue(!text.contains("canary-"), text);
        for (String text : answers) assertTrue(!text.contains("canary-"), text);
    }

    // --- An environment that somebody has chosen ---

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-env/admin")
    void anInvoiceOfTheTestEnvironmentIsNeverTakenForARealOne() {
        String t = "inv-env";
        shop(t, "VND", "Deduction");
        try (FakeSepay sepay = new FakeSepay()) {
            sepayIsLive(t, sepay);
            String shift = shift(t, "K1", AN);
            Document sale = sell(t, shift, Map.of(), "LATTE 3 54000 8 12000");
            jobs.runFor(t);
            assertEquals("Pending 0 retail-einvoice-sepay.environment-missing true null", said(t, sale, "status", "attempts", "reason_code", "open", "environment"));
            int version = invoice(t, sale).version();
            jobs.runFor(t);
            assertEquals(version, invoice(t, sale).version());   // said once
            assertEquals(List.of(), sepay.sent);

            enter(t, "environment", "sandbox");
            Document back = giveBack(t, shift, sale, 1, 54_000);
            settle(t, List.of(sale, back));
            for (Document r : List.of(sale, back)) assertEquals("Issued (test) Test true false pos.invoice.only-test", said(t, r, "status", "environment", "open", "to_check", "reason_code"));
            in(t).get("/api/doc/PosInvoice?open=true&environment=Test").then().body("name", containsInAnyOrder(sale.name(), back.name()));
            assertEquals(List.of(t + "-sandbox " + sale.name(), t + "-sandbox " + back.name()), sepay.sent);

            // Real ones from now on. Those of the sandbox stay what they are until somebody wants real ones for them.
            enter(t, "environment", "production");
            Document later = giveBack(t, shift, sale, 1, 54_000);
            jobs.runFor(t);
            assertEquals("Issued (test)", status(t, sale));
            assertEquals("Pending 0 pos.invoice.original-is-test", said(t, later, "status", "attempts", "reason_code"));
            assertEquals(2, sepay.sent.size());
            for (Document r : List.of(sale, back)) in(t).body("{}").put("/api/doc/PosInvoice/" + r.name()).then().statusCode(200).body("data.status", equalTo("Pending")).body("data.number", nullValue());
            settle(t, List.of(sale, back, later));
            for (Document r : List.of(sale, back, later)) assertEquals("Issued Production false null", said(t, r, "status", "environment", "open", "reason_code"));
            assertEquals(List.of(t + "-production " + sale.name(), t + "-production " + back.name(), t + "-production " + later.name()), sepay.sent.subList(2, 5));
            in(t).get("/api/doc/PosInvoice?open=true").then().body("name", equalTo(List.of()));

            // And back again: a test cannot correct a real invoice.
            enter(t, "environment", "sandbox");
            Document last = giveBack(t, shift, sale, 1, 54_000);
            jobs.runFor(t);
            assertEquals("Pending pos.invoice.original-is-real", said(t, last, "status", "reason_code"));
            assertEquals(5, sepay.sent.size());
        } finally {
            forget(t);
        }
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-moved/admin")
    void anInvoiceUnderWayIsNotAskedForWithAnotherAccountOrEnvironment() {
        String t = "inv-moved";
        shop(t, "VND", "Deduction");
        try (FakeSepay sepay = new FakeSepay()) {
            sepayIsLive(t, sepay);
            enter(t, "environment", "production");
            String shift = shift(t, "K1", AN);
            sepay.slow = true;
            Document sale = latte(t, shift);
            jobs.runFor(t);
            assertEquals("Pending Production", said(t, sale, "status", "environment"));
            String place = invoice(t, sale).getString("sent_to");
            assertTrue(place.startsWith("production:") && !place.contains(t), place);
            Document lost = latte(t, shift);   // its pod died while it was asking
            set(t, lost, Map.of("status", "Issuing", "attempts", 1, "provider", "retail-einvoice-sepay@1.0.0", "sent_to", place, "environment", "Production", "asked_at", "2026-01-01T00:00:00+07:00"));

            sepay.shops.put("another", "another-secret");
            for (String[] now : new String[][] {{"production-client-id", "another", "production-client-secret", "another-secret"}, {"environment", "sandbox", "environment", "sandbox"}}) {
                enter(t, now[0], now[1]);
                enter(t, now[2], now[3]);
                if (status(t, sale).equals("Pending")) staysUnderWayForAWhile(t, sale);
                for (Document r : List.of(sale, lost)) {
                    due(t, r);
                    jobs.runFor(t);
                    assertEquals("Unclear Production pos.invoice.other-account", said(t, r, "status", "environment", "reason_code"));
                    in(t).body("{}").put("/api/doc/PosInvoice/" + r.name()).then().statusCode(422).body("details.code", contains("pos.invoice.release-needed"));
                }
                assertEquals(1, sepay.sent.size(), sepay.sent.toString());
            }
            // The former one is entered again, and it goes on by itself.
            enter(t, "environment", "production");
            enter(t, "production-client-id", t + "-production");
            enter(t, "production-client-secret", "secret-of-" + t + "-production");
            sepay.slow = false;
            jobs.runFor(t);
            assertEquals("Issued Production", said(t, sale, "status", "environment"));
            assertEquals(List.of(t + "-production " + sale.name()), sepay.sent.stream().filter(s -> s.endsWith(sale.name())).toList());
        } finally {
            forget(t);
        }
    }

    @Test
    @TestSecurity(user = BOSS, roles = {"/tenants/inv-unknown/store-manager", "/tenants/inv-unknown/accountant"})
    void aFailureThatNobodyKnowsIsSentAgainOnlyWhenAnAccountantSaysSo() {
        String t = "inv-unknown";
        shop(t, "VND", "Deduction");
        try (FakeSepay sepay = new FakeSepay()) {
            sepayIsLive(t, sepay);
            enter(t, "environment", "production");
            Document sale = latte(t, shift(t, "K1", AN));
            sepay.fail = "Một câu chưa ai từng thấy";
            jobs.runFor(t);
            due(t, sale);
            jobs.runFor(t);
            assertEquals("Unclear retail-einvoice-sepay.unconfirmed true", said(t, sale, "status", "reason_code", "open"));
            assertTrue(invoice(t, sale).getString("reason").contains(sepay.fail), invoice(t, sale).getString("reason"));
            String url = "/api/doc/PosInvoice/" + sale.name();
            in(t).body("{}").put(url).then().statusCode(422).body("details.code", contains("pos.invoice.release-needed"));
            in(t).body("{\"buyer_name\":\"An\"}").put(url).then().statusCode(422).body("details.code", contains("pos.invoice.may-exist"));
            sepay.fail = null;
            approvedBySomebodyElse(t, sepay(sepay, "1.0.1"));
            due(t, sale);
            jobs.runFor(t);
            assertEquals("Unclear retail-einvoice-sepay.unconfirmed retail-einvoice-sepay@1.0.1", said(t, sale, "status", "reason_code", "provider"));   // asked, and what there is to do stays
            assertEquals(1, sepay.sent.stream().filter(s -> s.endsWith(sale.name())).count());
            in(t).body("{\"resend_reason\":\"SePay says there is none\",\"buyer_name\":\"An\"}").put(url).then().statusCode(200).body("data.releases.decision", contains("Send again"));
            settle(t, List.of(sale));
            assertEquals(2, sepay.sent.stream().filter(s -> s.endsWith(sale.name())).count());
        } finally {
            forget(t);
        }
    }

    // --- One shop does not wait for another ---

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-many-0/admin")
    void aProviderThatDoesNotAnswerOneShopKeepsUpNoOther() throws Exception {
        int shops = 16;
        Map<String, Document> sales = new LinkedHashMap<>();
        try (FakeSepay sepay = new FakeSepay()) {
            for (int i = 0; i < shops; i++) {
                String t = "inv-many-" + i;
                shop(t, "VND", "Deduction");
                sepayIsLive(t, sepay);
                enter(t, "environment", "production");
                String shift = shift(t, "K1", AN);
                for (int n = 0; n < (i == 0 ? 12 : 1); n++) sales.put(t, latte(t, shift));
            }
            String stuck = "inv-many-0";
            sepay.hanging.add(stuck + "-production");
            long started = System.nanoTime();
            jobs.startApart(stuck);
            Thread.sleep(300);   // it has begun to wait
            for (int round = 0; round < 60 && sales.entrySet().stream().anyMatch(e -> !e.getKey().equals(stuck) && !status(e.getKey(), e.getValue()).equals("Issued")); round++) {
                for (Map.Entry<String, Document> e : sales.entrySet()) {
                    if (e.getKey().equals(stuck) || status(e.getKey(), e.getValue()).equals("Pending")) {
                        if (!e.getKey().equals(stuck) && "1".equals(said(e.getKey(), e.getValue(), "attempts"))) dueUnlessClaimed(e.getKey(), e.getValue());
                        jobs.startApart(e.getKey());
                    }
                }
                Thread.sleep(100);
            }
            for (Map.Entry<String, Document> e : sales.entrySet()) {
                if (!e.getKey().equals(stuck)) assertEquals("Issued", status(e.getKey(), e.getValue()), () -> e.getKey() + ": " + invoice(e.getKey(), e.getValue()).getString("reason"));
            }
            assertEquals(1, sepay.sent.stream().filter(s -> s.endsWith(sales.get("inv-many-1").name())).count());

            // To be asked and to get no answer is not to have sent anything, so everything about the invoice can still be changed.
            Document waits = sales.get(stuck);
            while (!"retail-einvoice-sepay.unreachable".equals(said(stuck, waits, "reason_code")) && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(40)) {
                jobs.startApart(stuck);
                Thread.sleep(100);
            }
            assertEquals("Pending 0 retail-einvoice-sepay.unreachable null", said(stuck, waits, "status", "attempts", "reason_code", "asked_at"));
            in(stuck).body("{\"buyer_name\":\"An\"}").put("/api/doc/PosInvoice/" + waits.name()).then().statusCode(200);
            assertTrue(sepay.sent.stream().noneMatch(s -> s.startsWith(stuck)), sepay.sent.toString());
        } finally {
            for (int i = 0; i < shops; i++) forget("inv-many-" + i);
        }
    }

    /** The scheduler works too, and may have been faster. */
    private void dueUnlessClaimed(String tenant, Document receipt) {
        Document d = invoice(tenant, receipt);
        if (d.getString("status").equals("Pending")) {
            TenantContext.run(tenant, () -> store.updateSystemFields("PosInvoice", d.name(), d.version(), Map.of("next_attempt", "2026-01-01T00:00:00+07:00")));
        }
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-prepare/admin")
    void whatGoesWrongBeforeTheCallDoesNotCountAsOne() {
        String t = "inv-prepare";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        Document sale = sell(t, shift, Map.of(), "LATTE 2 54000 8 8000");
        Document back = giveBack(t, shift, sale, 1, 54_000);
        vietnamIsLive(t);
        jobs.runFor(t);
        Map<String, Object> broken = new HashMap<>();
        broken.put("correction", null);
        set(t, back, broken);
        due(t, back);
        jobs.runFor(t);
        assertEquals("Pending 0 pos.invoice.not-prepared null null", said(t, back, "status", "attempts", "reason_code", "asked_at", "environment"));
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-canary/admin")
    void anInvoiceUnderWayGoesOnWhenItsProviderServesAgain() {
        String t = "inv-canary";
        shop(t, "VND", "Deduction");
        service.background = true;
        approve(t, background()).statusCode(200);
        Document sale = latte(t, shift(t, "K1", AN));
        jobs.runFor(t);
        assertEquals("Pending 1", said(t, sale, "status", "attempts"));
        service.background = false;
        approve(t, vietnam("other-einvoice-vn")).statusCode(200);
        due(t, sale);
        jobs.runFor(t);
        assertEquals("Unclear", status(t, sale));
        service.background = true;
        approve(t, background()).statusCode(200);   // the trial was no success
        service.finished.add(sale.name());
        jobs.runFor(t);
        assertEquals("Issued", said(t, sale, "status"));
        assertEquals(1, service.issued.size());
    }

    /** Whoever was asked last may still be working on it, so nobody may have it sent again yet. Afterwards the time for that is over. */
    private void staysUnderWayForAWhile(String tenant, Document receipt) {
        OffsetDateTime now = TenantContext.call(tenant, () -> clock.now()).toOffsetDateTime();
        String url = "/api/doc/PosInvoice/" + receipt.name();
        for (int minutes : List.of(1, 128)) {
            set(tenant, receipt, Map.of("next_attempt", now.minusMinutes(minutes).toString()));
            jobs.runFor(tenant);
            assertEquals("Pending", status(tenant, receipt));
            in(tenant).body("{\"resend_reason\":\"x\"}").put(url).then().statusCode(422).body("details.code", contains("pos.invoice.under-way"));
        }
        set(tenant, receipt, Map.of("next_attempt", now.minusMinutes(131).toString()));
    }

    // --- What accountants decide ---

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-day/accountant")
    void anAccountantGivesTheInvoicesOfAWholeDayAnotherDate() {
        String t = "inv-day";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        approvedBySomebodyElse(t, vietnam("test.retail-vn"));
        LocalDate today = TenantContext.call(t, () -> clock.today());
        LocalDate sold = today.minusDays(1);
        List<Document> day = IntStream.range(0, 5).mapToObj(i -> latte(t, shift)).toList();
        Document other = latte(t, shift);
        List<Map<String, Object>> states = List.of(Map.of("status", "Refused", "provider", "test.retail-vn@1.0.0"), Map.of("status", "Pending", "next_attempt", today.plusDays(1) + "T00:00:00+07:00"),
                Map.of("status", "Issued (test)", "attempts", 1, "environment", "Test", "number", "T1"), Map.of("status", "Unclear", "attempts", 1, "provider", "test.retail-vn@1.0.0",
                        "next_attempt", today.plusDays(1) + "T00:00:00+07:00"), Map.of("status", "Issued", "open", false, "attempts", 1, "number", "9"));
        for (int i = 0; i < 5; i++) {
            Map<String, Object> state = new HashMap<>(states.get(i));
            state.put("business_date", sold.toString());
            set(t, day.get(i), state);
        }
        set(t, other, Map.of("status", "Refused", "provider", "test.retail-vn@1.0.0"));

        String url = "/api/doc/PosInvoiceDate";
        String wrong = in(t).body("{\"business_date\":\"" + sold + "\",\"invoice_date\":\"" + today.plusDays(1) + "\",\"note\":\"x\"}").post(url).then().statusCode(201).extract().path("name");
        in(t).post(url + "/" + wrong + "/submit").then().statusCode(422).body("details.code", contains("pos.invoice.date-out-of-range"));
        String name = in(t).body("{\"business_date\":\"" + sold + "\",\"invoice_date\":\"" + today + "\",\"note\":\"the quota was used up\"}").post(url).then().statusCode(201).extract().path("name");
        assertEquals(List.of(), service.asked);   // a draft decides nothing
        in(t).post(url + "/" + name + "/submit").then().statusCode(200).body("data.changed", equalTo(3)).body("data.left_out", equalTo(1)).body("data.decided_by", equalTo(BINH));
        jobs.runFor(t);
        for (int i = 0; i < 3; i++) {
            assertEquals("Issued Production", said(t, day.get(i), "status", "environment"));
            assertEquals(today.toString(), told(day.get(i)).path("invoice_date").asText());
        }
        assertEquals("Unclear", status(t, day.get(3)));
        assertEquals("9", said(t, day.get(4), "number"));
        assertEquals("Refused null", said(t, other, "status", "invoice_date"));   // of another day
        assertEquals(3, service.asked.size());
    }

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-hand/accountant")
    void anInvoiceMadeInThePortalIsEnteredAndNothingIsSentAnyMore() {
        String t = "inv-hand";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        approvedBySomebodyElse(t, vietnam("test.retail-vn"));
        Document refused = sell(t, shift, Map.of("buyer_tax_code", "123"), "LATTE 2 54000 8 8000");
        Document second = sell(t, shift, Map.of("buyer_tax_code", "123"), "LATTE 1 54000 8 4000");
        jobs.runFor(t);
        assertEquals("Refused", status(t, refused));
        String url = "/api/doc/PosInvoice/";
        in(t).body("{\"record_number\":\"77\",\"record_reason\":\"made in the portal\"}").put(url + refused.name()).then().statusCode(422).body("details.code", contains("pos.invoice.record-incomplete"));
        String made = "{\"record_series\":\"1C26TSE\",\"record_number\":\"%s\",\"record_reason\":\"made in the portal\"}";
        in(t).body(made.formatted("76")).put(url + refused.name()).then().statusCode(200).body("data.status", equalTo("Issued"));
        in(t).body(made.formatted("77")).put(url + refused.name()).then().statusCode(200)   // the first was a slip
                .body("data.status", equalTo("Issued")).body("data.recorded", equalTo(true)).body("data.open", equalTo(false)).body("data.series", equalTo("1C26TSE")).body("data.number", equalTo("77"))
                .body("data.record_number", nullValue()).body("data.releases.decision", contains("Entered by hand", "Entered by hand")).body("data.releases.released_by", contains(BINH, BINH));
        in(t).body(made.formatted("77")).put(url + second.name()).then().statusCode(422).body("details.code", contains("pos.invoice.number-taken"));
        in(t).body("{\"buyer_name\":\"x\"}").put(url + refused.name()).then().statusCode(422).body("details.code", contains("pos.invoice.not-now"));

        // A return of it cannot be sent either. Not even another version of the plugin tries.
        Document back = giveBack(t, shift, refused, 1, 54_000);
        jobs.runFor(t);
        assertEquals("Refused 0 pos.invoice.original-recorded", said(t, back, "status", "attempts", "reason_code"));
        int asked = service.asked.size();
        approvedBySomebodyElse(t, vietnam("other-einvoice-vn"));
        jobs.runFor(t);
        assertTrue(!service.asked.contains(back.name()) && service.asked.subList(asked, service.asked.size()).stream().noneMatch(refused.name()::equals), service.asked.toString());
        in(t).body(made.formatted("78")).put(url + back.name()).then().statusCode(200).body("data.status", equalTo("Issued"));
        in(t).get("/api/doc/PosInvoice?open=true").then().body("name", contains(second.name()));
    }

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-entered/accountant")
    void whatIsEnteredByHandHasADateThatCanBeAndTheBuyerThatWasSent() {
        String t = "inv-entered";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        Document free = latte(t, shift);
        Document unclear = sell(t, shift, Map.of("buyer_name", "Công ty An"), "LATTE 1 54000 8 4000");
        Document back = giveBack(t, shift, free, 1, 54_000);
        set(t, unclear, Map.of("status", "Unclear", "attempts", 1, "provider", "former@1.0.0"));
        LocalDate today = TenantContext.call(t, () -> clock.today());
        String made = "{\"record_series\":\"1C26TSE\",\"record_number\":\"%s\",\"record_reason\":\"made in the portal\",\"%s\":\"%s\"}";
        String url = "/api/doc/PosInvoice/";
        for (Object wrong : List.of("2020-01-01", today.minusDays(1), today.plusDays(1))) {
            in(t).body(made.formatted("1", "invoice_date", wrong)).put(url + free.name()).then().statusCode(422).body("details.code", contains("pos.invoice.date-out-of-range"));
        }
        in(t).body(made.formatted("1", "buyer_name", "x")).put(url + unclear.name()).then().statusCode(422).body("details.code", contains("pos.invoice.may-exist"));
        in(t).body(made.formatted("1", "buyer_name", "x")).put(url + back.name()).then().statusCode(422).body("details.code", contains("pos.invoice.buyer-of-original"));

        in(t).body(made.formatted("1", "invoice_date", today)).put(url + unclear.name()).then().statusCode(200).body("data.status", equalTo("Issued")).body("data.invoice_date", equalTo(today.toString()));
        // Nor does it change by correcting the number afterwards.
        in(t).body(made.formatted("2", "buyer_name", "x")).put(url + unclear.name()).then().statusCode(422).body("details.code", contains("pos.invoice.may-exist"));
        in(t).body(made.formatted("3", "buyer_name", "Bình")).put(url + free.name()).then().statusCode(200).body("data.buyer_name", equalTo("Bình"));
    }

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-number/accountant")
    void peopleWhoEnterOneNumberAtTheSameMomentDoNotBothSucceed() throws Exception {
        String t = "inv-number";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        List<Document> sales = IntStream.range(0, 4).mapToObj(i -> latte(t, shift)).toList();
        try (ExecutorService people = Executors.newFixedThreadPool(sales.size())) {
            for (int number = 1; number <= 10; number++) {
                String record = "{\"record_series\":\"1C26TSE\",\"record_number\":\"" + number + "\",\"record_reason\":\"made in the portal\"}";
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Integer>> answers = sales.stream().map(sale -> people.submit(() -> {
                    start.await();
                    return in(t).body(record).put("/api/doc/PosInvoice/" + sale.name()).statusCode();
                })).toList();
                start.countDown();
                List<Integer> codes = new ArrayList<>();
                for (Future<Integer> answer : answers) codes.add(answer.get(60, TimeUnit.SECONDS));
                codes.sort(null);
                assertEquals(List.of(200, 422, 422, 422), codes, "number " + number);
            }
        }
    }

    // --- When it was sold ---

    @Test
    void anInvoiceCarriesTheTimeOfTheSaleAndNotOfItsArrival() {
        String t = "inv-time";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        OffsetDateTime now = TenantContext.call(t, () -> clock.now().toOffsetDateTime());
        TenantContext.run(t, () -> store.updateSystemFields("PosShift", shift, store.get("PosShift", shift).orElseThrow().version(), Map.of("opened_at", now.minusDays(1).toString())).orElseThrow());
        // Without internet since yesterday, on a device whose clock is two hours ahead and which knows that
        Document late = sell(t, shift, Map.of("device_time", now.minusDays(1).toString(), "clock_offset", 7200), "LATTE 1 54000 8 4000");
        assertEquals("true", late.getString("time_differs"));
        assertEquals(now.minusDays(1).toInstant(), toldTime(t, late));
        // The same with a clock that is two hours behind
        Document slow = sell(t, shift, Map.of("device_time", now.minusDays(1).toString(), "clock_offset", -7200), "LATTE 1 54000 8 4000");
        assertEquals("true", slow.getString("time_differs"));
        assertEquals(now.minusDays(1).toInstant(), toldTime(t, slow));
        Document alittle = sell(t, shift, Map.of("device_time", now.plusMinutes(9).toString()), "LATTE 1 54000 8 4000");
        assertEquals(now.plusMinutes(9).toInstant(), toldTime(t, alittle));
        // Its clock is ahead, and nobody knew: it cannot have been sold after it arrived.
        Document ahead = sell(t, shift, Map.of("device_time", now.plusHours(2).toString()), "LATTE 1 54000 8 4000");
        assertEquals(OffsetDateTime.parse(ahead.getString("received_at")).toInstant(), toldTime(t, ahead));
        // Nor before its shift was opened, by more than clocks may differ
        Document early = sell(t, shift, Map.of("device_time", now.minusDays(1).minusMinutes(9).toString()), "LATTE 1 54000 8 4000");
        assertEquals(now.minusDays(1).minusMinutes(9).toInstant(), toldTime(t, early));
        Document before = sell(t, shift, Map.of("device_time", now.minusDays(1).minusMinutes(11).toString()), "LATTE 1 54000 8 4000");
        assertEquals(OffsetDateTime.parse(before.getString("received_at")).toInstant(), toldTime(t, before));
    }

    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-other-day/accountant")
    void aSaleWithATimeThatCannotBeIsNotInvoicedWithTheDayOnWhichItHappenedToArrive() {
        String t = "inv-other-day";
        shop(t, "VND", "Deduction");
        try (FakeSepay sepay = new FakeSepay()) {
            sepayIsLive(t, sepay);
            enter(t, "environment", "production");
            String shift = shift(t, "K1", AN);
            OffsetDateTime now = TenantContext.call(t, () -> clock.now().toOffsetDateTime());
            OffsetDateTime opened = now.minusDays(1);
            TenantContext.run(t, () -> store.updateSystemFields("PosShift", shift, store.get("PosShift", shift).orElseThrow().version(),
                    Map.of("opened_at", opened.toString(), "business_date", opened.toLocalDate().toString())).orElseThrow());
            // Before its shift, after its arrival, and so far ahead that the invoice would go out by itself some day
            for (OffsetDateTime wrong : List.of(now.minusDays(5), now.plusHours(2), now.plusDays(3))) {
                Document sale = sell(t, shift, Map.of("device_time", wrong.toString()), "LATTE 1 54000 8 4000");
                assertEquals(opened.toInstant(), toldTime(t, sale));
                jobs.runFor(t);
                assertEquals("Refused retail-einvoice-sepay.another-day", said(t, sale, "status", "reason_code"));
                assertEquals(List.of(), sepay.sent);
            }
        } finally {
            forget(t);
        }
    }

    private java.time.Instant toldTime(String tenant, Document sale) { return TenantContext.call(tenant, () -> receipts.of(sale, invoice(tenant, sale)).time().toInstant()); }

    // --- Years of invoices ---

    /** The receipt is locked while its invoice is made, and the job looks every few seconds: neither may read what was issued long ago. */
    @Test
    @TestSecurity(user = BINH, roles = "/tenants/inv-history/accountant")
    void invoicesIssuedLongAgoAreNotReadAgain() {
        String t = "inv-history";
        shop(t, "VND", "Deduction");
        String shift = shift(t, "K1", AN);
        Document sale = sell(t, shift, Map.of(), "LATTE 5 54000 8 20000");
        List<Document> returns = List.of(giveBack(t, shift, sale, 1, 54_000), giveBack(t, shift, sale, 1, 54_000));
        Document byHand = latte(t, shift);
        LocalDate today = TenantContext.call(t, () -> clock.today());
        // Of the same shop and environment, every fourth one of a return
        TenantContext.run(t, () -> tx.inTenantTx(conn -> {
            try (var st = conn.createStatement()) {
                st.execute("INSERT INTO astra_doc (tenant_id, doctype, name, docstatus, owner, created_at, modified_at, data) SELECT '" + t + "', 'PosInvoice', 'OLD' || n, 0, 'u', "
                        + "now() - n * interval '1 hour', now() - n * interval '1 hour', (SELECT data FROM astra_doc WHERE doctype = 'PosInvoice' AND name = '" + byHand.name() + "') "
                        + "|| jsonb_build_object('receipt', 'OLD' || n, 'receipt_number', 'OLD' || n, 'status', 'Issued', 'open', false, 'environment', 'Production', 'series', 'OLD', 'number', n::text, "
                        + "'correction', 1, 'business_date', (current_date - 2 - n / 100)::text) || CASE WHEN n % 4 = 0 THEN jsonb_build_object('kind', 'Return', 'original', 'OLD' || (n - 1)) ELSE '{}' END "
                        + "FROM generate_series(1, 8000) n");
                st.execute("ANALYZE astra_doc");   // as autovacuum does after so many new rows
            }
            return null;
        }));
        Map<String, Runnable> work = new LinkedHashMap<>();
        work.put("sale", () -> latte(t, shift));
        work.put("return", () -> giveBack(t, shift, sale, 1, 54_000));
        work.put("next correction", () -> assertEquals(returns.get(1).name(), receipts.correction(sale.name(), 2).orElseThrow().name()));
        work.put("no correction", () -> assertTrue(receipts.correction(byHand.name(), 1).isEmpty()));
        work.put("what waits", () -> assertEquals(4, receipts.waiting("Pending", "Pending (no provider)", "Issuing", "Refused", "Unclear").size()));
        work.put("entered by hand", () -> store.update("PosInvoice", byHand.name(), Map.of("record_series", "NEW", "record_number", "77", "record_reason", "made in the portal")).orElseThrow());
        work.put("another date for a day", () -> {
            String name = store.insert("PosInvoiceDate", Map.of("business_date", today.toString(), "invoice_date", today.toString(), "store", "S1", "note", "x"), BINH).name();
            assertEquals("4", store.submit("PosInvoiceDate", name).orElseThrow().getString("changed"));
        });
        Map<String, Long> read = new LinkedHashMap<>();
        work.forEach((name, call) -> {
            if (name.equals("entered by hand")) {
                QuarkusMock.installMockForType(new RequestCaller() {   // as if signed in; the rows are counted inside one transaction, which no request can share
                    @Override public String userId() { return BINH; }
                    @Override public Set<String> roles() { return Set.of("accountant"); }
                }, RequestCaller.class);
            }
            for (String rebuilt : List.of("", "original", "number", "environment", "business_date", "store", "open", "status")) {
                read.put(rebuilt.isEmpty() ? name : name + ", index of " + rebuilt + " new", rowsRead(t, rebuilt, call));
            }
        });
        System.out.println("rows read with 8,000 old invoices: " + read);
        read.values().removeIf(rows -> rows <= 200);
        assertEquals(Map.of(), read);
    }

    /** Ends a transaction without keeping what it did, and carries out what it read. */
    private static final class Read extends RuntimeException {
        private final long rows;

        private Read(long rows) {
            super(null, null, false, false);
            this.rows = rows;
        }
    }

    /**
     * Documents that {@code work} reads, by PostgreSQL's own count; what it changes is taken back.
     *
     * @param rebuilt a field whose index is made anew first, or empty. Of two indexes that seem equally good PostgreSQL takes
     *                one by their age, so work that asks for two fields at once is only safe if it is with either of them new.
     */
    private long rowsRead(String tenant, String rebuilt, Runnable work) {
        return assertThrows(Read.class, () -> TenantContext.run(tenant, () -> tx.inTenantTx(conn -> {
            if (!rebuilt.isEmpty()) rebuild(conn, "astra_doc_pf_" + rebuilt);
            long before = counted(conn);   // what earlier transactions of this connection read may still be among it
            work.run();
            throw new Read(counted(conn) - before);
        }))).rows;
    }

    private static void rebuild(java.sql.Connection conn, String index) throws java.sql.SQLException {
        try (var st = conn.createStatement()) {
            String definition;
            try (var rs = st.executeQuery("SELECT pg_get_indexdef('" + index + "'::regclass)")) {
                rs.next();
                definition = rs.getString(1);
            }
            st.execute("DROP INDEX " + index);
            st.execute(definition);
        }
    }

    private static long counted(java.sql.Connection conn) throws java.sql.SQLException {
        try (var rs = conn.createStatement().executeQuery("SELECT coalesce(sum(seq_tup_read + coalesce(idx_tup_fetch, 0)), 0) FROM pg_stat_xact_user_tables WHERE relname LIKE 'astra\\_doc%'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // --- What was sold for less ---

    /** Combos and percentages leave amounts that no single price explains. A return gives back a part of them, to the dong. */
    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-offers/admin")
    void salesAndReturnsWithDiscountsAndCombosAddUpToTheDong() {
        String t = "inv-offers";
        shop(t, "VND", "Deduction");
        java.util.Random random = new java.util.Random(11);
        try (FakeSepay sepay = new FakeSepay()) {
            sepayIsLive(t, sepay);
            enter(t, "environment", "production");
            String book = TenantContext.call(t, () -> {
                store.insert("TaxCategory", Map.of("code", "VAT8", "receipt_label", "VAT 8%", "rate_percent", 8), "fixture");
                store.insert("TaxCategory", Map.of("code", "VAT10", "receipt_label", "VAT 10%", "rate_percent", 10), "fixture");
                for (String i : List.of("TEA 33333 VAT8", "CAKE 24900 VAT10", "WATER 9900 VAT8")) {
                    String[] p = i.split(" ");
                    store.insert("Item", Map.of("code", p[0], "title", p[0], "group", "G", "stock_unit", "CUP", "sellable", true, "sale_price", Integer.parseInt(p[1]), "tax_category", p[2]), "fixture");
                }
                String today = clock.today().toString();
                for (Map<String, Object> offer : List.of(
                        Map.<String, Object>of("title", "Set", "kind", "Combo", "combo_price", 49_999, "priority", 5, "combo", List.of(Map.of("item", "TEA"), Map.of("item", "CAKE")), "start_date", today),
                        Map.<String, Object>of("title", "Off", "kind", "PercentOff", "percent", 7, "applies_to", List.of(Map.of("item", "TEA"), Map.of("item", "WATER")), "start_date", today))) {
                    store.submit("PosPromotion", store.insert("PosPromotion", offer, "fixture").name()).orElseThrow();
                }
                return store.insert("PosPriceBook", Map.of(), "fixture").name();
            });
            String shift = shift(t, "K1", AN);
            for (int n = 0; n < 6; n++) {
                Document sale = priced(t, shift, book, "TEA " + (2 + random.nextInt(5)), "CAKE " + (1 + random.nextInt(4)), "WATER " + (1 + random.nextInt(3)));
                assertTrue(TenantContext.call(t, () -> sale.money("discount").minorUnits()) > 0);
                Map<String, Integer> left = new LinkedHashMap<>();
                sale.rows("lines").forEach(l -> left.put(l.id(), Integer.parseInt(l.getString("quantity"))));
                List<Document> all = new ArrayList<>(List.of(sale));
                while (left.values().stream().anyMatch(q -> q > 0)) {
                    Map<String, Integer> pieces = new LinkedHashMap<>();
                    left.forEach((line, q) -> { if (q > 0 && random.nextBoolean()) pieces.put(line, 1 + random.nextInt(q)); });
                    if (pieces.isEmpty()) continue;
                    pieces.forEach((line, q) -> left.merge(line, -q, Integer::sum));
                    all.add(giveBack(t, shift, sale, pieces));
                }
                settle(t, all);
                long total = 0;
                long tax = 0;
                for (Document r : all) {
                    JsonNode sent = sepay.bodies.get(r.name());
                    long net = 0;
                    long vat = 0;
                    for (JsonNode i : sent.path("items")) {   // as SePay works it out
                        net += i.path("quantity").decimalValue().multiply(i.path("unit_price").decimalValue()).subtract(i.path("discount_amount").decimalValue())
                                .setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
                        vat += i.path("tax_amount").asLong();
                    }
                    int sign = r == sale ? 1 : -1;
                    long paid = TenantContext.call(t, () -> r.money("total").minorUnits());
                    assertEquals(sign * paid, sent.path("total_amount").asLong());
                    assertEquals(sign * paid, net + vat, sent.toString());
                    assertEquals(sign * TenantContext.call(t, () -> r.money("tax").minorUnits()), vat);
                    total += net + vat;
                    tax += vat;
                }
                assertEquals("0 0", total + " " + tax);   // everything was given back
            }
        } finally {
            forget(t);
        }
    }

    /** What a till with this price book rings up. */
    private Document priced(String tenant, String shift, String book, String... lines) {
        return TenantContext.call(tenant, () -> {
            Map<String, Object> r = receipt(shift);
            List<Cart.Line> cart = new ArrayList<>();
            for (String line : lines) cart.add(new Cart.Line("r" + cart.size(), line.split(" ")[0], Integer.parseInt(line.split(" ")[1]), List.of()));
            Priced priced = books.version(book).orElseThrow().price(new Cart("S1", clock.now().toLocalDateTime(), cart));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (int i = 0; i < lines.length; i++) {
                Priced.Line p = priced.lines().get(i);
                Map<String, Object> row = new HashMap<>(Map.of("item", cart.get(i).item(), "quantity", Integer.parseInt(lines[i].split(" ")[1]), "unit_price", p.unitPrice(), "discount", p.discount(), "net", p.net(),
                        "tax_rate", p.taxRate(), "tax", p.tax()));
                if (p.promotion() != null) row.put("promotion", p.promotion());
                rows.add(row);
            }
            r.putAll(Map.of("price_book", book, "lines", rows, "total", priced.total(), "payments", List.of(Map.of("method", "Cash", "amount", priced.total()))));
            return submitted(r, AN);
        });
    }

    /** @param pieces how many of each line; what they are worth is for the server to say */
    private Document giveBack(String tenant, String shift, Document original, Map<String, Integer> pieces) {
        return TenantContext.call(tenant, () -> {
            Map<String, Object> r = receipt(shift);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Document.Row line : original.rows("lines")) {
                if (pieces.containsKey(line.id())) rows.add(Map.of("item", line.getString("item"), "original_line", line.id(), "quantity", pieces.get(line.id())));
            }
            r.putAll(Map.of("kind", "Return", "original", original.name(), "lines", rows));
            Document draft = store.insert("PosSale", r, BOSS);
            store.update("PosSale", draft.name(), Map.of("payments", List.of(Map.of("method", "Cash", "amount", draft.get("total"))))).orElseThrow();
            return store.submit("PosSale", draft.name()).orElseThrow();
        });
    }

    // --- What the provider is told ---

    @Test
    @TestSecurity(user = BOSS, roles = {"/tenants/inv-amounts/admin", "/tenants/inv-direct/admin"})
    void theProviderGetsTheAmountsOfTheReceipt() {
        String t = "inv-amounts";
        shop(t, "VND", "Deduction");
        vietnamIsLive(t);
        Document sale = sell(t, shift(t, "K1", AN), Map.of(), "LATTE 2 54000 8 8000", "BOOK 1 50000 -");
        jobs.runFor(t);
        JsonNode told = told(sale);
        assertEquals("158000 8000 deduction 0101234567 S1 Cash", told.path("total").asText() + " " + told.path("vat").asText() + " " + told.path("tax_method").asText() + " "
                + told.at("/seller/tax_code").asText() + " " + told.at("/store/code").asText() + " " + told.at("/payments/0/method").asText());
        assertEquals("{\"item\":\"LATTE\",\"description\":\"The LATTE\",\"quantity\":2,\"unit\":\"cup\",\"unit_price\":54000,\"discount\":0,\"amount\":108000,\"vat_rate\":8,\"vat\":8000}",
                told.at("/lines/0").toString());
        assertTrue(told.at("/lines/1/vat_rate").isNull() && told.at("/lines/1/vat").asInt() == 0, told.toString());   // exempt
        assertEquals("{\"name\":\"Bán cho người tiêu dùng\"}", told.path("buyer").toString());

        // 0.35 kg: a till sells whole pieces only, so this receipt is not one of a till.
        Currency dong = Currency.getInstance("VND");
        Document weighed = new Document("PosSale", new HashMap<>(sale.data())).name(UUID.randomUUID().toString()).currencies(f -> dong).rowCurrencies((a, b, c) -> dong);
        weighed.set("lines", List.of(new HashMap<>(Map.of("item", "CHERRY", "quantity", "0.35", "unit_price", 120_000, "net", 42_000, "tax_rate", 8, "tax", 3_111))))
                .set("total", 42_000).set("tax", 3_111).set("payments", List.of(new HashMap<>(Map.of("method", "Cash", "amount", 42_000))));
        Invoice invoice = TenantContext.call(t, () -> releases.plugin("einvoice.retail", null, RetailInvoiceProvider.class).orElseThrow().target()
                .issue(receipts.of(weighed, invoice(t, sale))));
        assertTrue(!invoice.number().isBlank());
        assertEquals("{\"item\":\"CHERRY\",\"description\":\"Cherries\",\"quantity\":0.35,\"unit\":\"kg\",\"unit_price\":120000,\"discount\":0,\"amount\":42000,\"vat_rate\":8,\"vat\":3111}",
                told(weighed).at("/lines/0").toString());
        assertEquals("42000 3111", told(weighed).path("total").asText() + " " + told(weighed).path("vat").asText());

        String direct = "inv-direct";
        shop(direct, "VND", "Direct");
        vietnamIsLive(direct);
        Document taxFree = sell(direct, shift(direct, "K1", AN), Map.of(), "LATTE 1 54000 -");
        TenantContext.run(direct, () -> store.update("Company", "company", Map.of("tax_method", "Deduction")).orElseThrow());   // since then
        jobs.runFor(direct);
        assertEquals("direct true 0", told(taxFree).path("tax_method").asText() + " " + told(taxFree).at("/lines/0/vat_rate").isNull() + " " + told(taxFree).path("vat").asText());
    }

    @Test
    @TestSecurity(user = BOSS, roles = {"/tenants/inv-sg/admin", "/tenants/inv-vn/admin"})
    void anotherCountryNeedsOnlyItsPluginAndTenantsStayApart() {
        shop("inv-vn", "VND", "Deduction");
        shop("inv-sg", "SGD", "Deduction");
        Document hanoi = latte("inv-vn", shift("inv-vn", "K1", AN));
        Document singapore = sell("inv-sg", shift("inv-sg", "K1", AN), Map.of(), "LATTE 2 5.45 9 0.90");
        approve("inv-sg", singapore(false)).statusCode(200).body("data.self_test", containsString("(SG)"));
        jobs.runFor("inv-vn");
        jobs.runFor("inv-sg");
        assertEquals("Issued", status("inv-sg", singapore));
        assertEquals("Pending (no provider)", status("inv-vn", hanoi));   // a release serves its own tenant only
        assertEquals("1090 90 9 545", String.join(" ", told(singapore).path("cents").asText(), told(singapore).path("gst").asText(), told(singapore).path("rate").asText(),
                told(singapore).path("unit_cents").asText()));
        assertEquals("test.retail-sg@1.0.0", invoice("inv-sg", singapore).getString("provider"));
        in("inv-vn").get("/api/doc/PosInvoice/" + singapore.name()).then().statusCode(404);
        in("inv-vn").get("/api/doc/PosInvoice").then().statusCode(200).body("name", contains(hanoi.name()));
    }

    // --- Who sees what ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/inv-cashier/cashier")
    void aCashierReadsTheInvoicesOfTheirOwnReceiptsOnly() {
        String t = "inv-cashier";
        shop(t, "VND", "Deduction");
        Document own = latte(t, shift(t, "K1", AN));
        Document other = latte(t, shift(t, "K2", BINH));
        String url = "/api/doc/PosInvoice";
        in(t).get(url + "/" + own.name()).then().statusCode(200).body("data.status", equalTo("Pending"));
        in(t).get(url + "/" + other.name()).then().statusCode(404);
        in(t).get(url).then().statusCode(200).body("name", contains(own.name()));
        in(t).body("{\"buyer_name\":\"x\"}").put(url + "/" + own.name()).then().statusCode(403);
        in(t).body("{\"receipt\":\"" + own.name() + "\"}").post(url).then().statusCode(403);
    }

    @Test
    @TestSecurity(user = BOSS, roles = "/tenants/inv-agent/store-manager")
    void anAgentSeesNeitherTheBuyerNorWhatTheProviderSaidAboutThem() {
        String t = "inv-agent";
        shop(t, "VND", "Deduction");
        Document sale = sell(t, shift(t, "K1", AN), Map.of("buyer_name", "Nguyễn An", "buyer_tax_code", "0312345678", "buyer_address", "9 Lê Lợi", "buyer_email", "an@example.com"),
                "LATTE 1 54000 8 4000");
        set(t, sale, Map.of("reason", "0312345678 is not registered"));
        for (String doctype : List.of("PosInvoice", "PosSale")) {
            String answer = in(t).header("Accept", "application/json, text/event-stream")
                    .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"get_document\",\"arguments\":{\"doctype\":\"" + doctype + "\",\"name\":\""
                            + sale.name() + "\"}}}")
                    .post("/mcp").then().statusCode(200).body("result.isError", not(equalTo(true))).extract().asString();
            assertTrue(answer.contains(sale.getString("printed_number")), answer);
            for (String personal : List.of("Nguyễn", "0312345678", "Lê Lợi", "example.com")) assertTrue(!answer.contains(personal), answer);
        }
    }

    @Test
    @TestSecurity(user = "u-bot", roles = "/tenants/inv-bot/release-bot")
    void theReleaseBotSeesNoInvoice() {
        String t = "inv-bot";
        shop(t, "VND", "Deduction");
        Document sale = latte(t, shift(t, "K1", AN));
        String url = "/api/doc/PosInvoice";
        in(t).get(url).then().statusCode(403);
        in(t).get(url + "/" + sale.name()).then().statusCode(403);
        in(t).body("{\"resend_reason\":\"x\"}").put(url + "/" + sale.name()).then().statusCode(403);
        in(t).body("{\"receipt\":\"" + sale.name() + "\"}").post(url).then().statusCode(403);
        for (String[] call : new String[][] {{"search_documents", "", "permission.read"}, {"get_document", ",\"name\":\"" + sale.name() + "\"", "permission.read"},
                {"create_document", ",\"data\":{\"receipt\":\"" + sale.name() + "\"}", "permission.create"}}) {
            in(t).header("Accept", "application/json, text/event-stream").body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + call[0]
                            + "\",\"arguments\":{\"doctype\":\"PosInvoice\"" + call[1] + "}}}")
                    .post("/mcp").then().statusCode(200).body("result.isError", equalTo(true)).body("result.structuredContent.code", equalTo(call[2]));
        }
    }

    // --- The jars that exist ---

    @Test
    void theInvoicePluginsForDeliveriesLoadAsTheyAre() throws IOException {
        for (String[] p : new String[][] {{"einvoice-vn", "vn.einvoice.astra.EInvoiceVn", "VN"}, {"einvoice-kh", "kh.einvoice.astra.EInvoiceKh", "KH"}}) {
            Path dir = PLUGINS.resolve(p[0] + "/src/main");
            LoadedPlugin plugin = host.loadApart(TestPlugins.jar(Files.readString(dir.resolve("resources/META-INF/astra-app.yaml")),
                    Map.of(p[1], Files.readString(dir.resolve("java/" + p[1].replace('.', '/') + ".java")))));
            assertEquals(p[2], plugin.as(EInvoiceProvider.class, LoadedPlugin.Outcome.NONE).country());
            host.discard(plugin);
        }
    }
}
