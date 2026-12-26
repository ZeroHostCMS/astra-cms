package vn.sepay.einvoice;

import io.astra.spi.app.PluginContext;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Localized;
import io.astra.spi.i18n.Messages;
import io.astra.spi.i18n.RetryLaterException;
import io.astra.spi.integration.PartnerHttp;
import io.astra.spi.integration.RetailInvoiceProvider.Buyer;
import io.astra.spi.integration.RetailInvoiceProvider.Earlier;
import io.astra.spi.integration.RetailInvoiceProvider.Invoice;
import io.astra.spi.integration.RetailInvoiceProvider.Line;
import io.astra.spi.integration.RetailInvoiceProvider.Original;
import io.astra.spi.integration.RetailInvoiceProvider.Payment;
import io.astra.spi.integration.RetailInvoiceProvider.Receipt;
import io.astra.spi.integration.RetailInvoiceProvider.Remark;
import io.astra.spi.integration.RetailInvoiceProvider.Seller;
import io.astra.spi.integration.RetailInvoiceProvider.Status;
import io.astra.spi.integration.RetailInvoiceProvider.Store;
import io.astra.spi.integration.RetailInvoiceProvider.TaxMethod;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SepayEInvoiceTest {

    private static final Line LATTE = new Line("LATTE", "Cà phê sữa (Lớn)", new BigDecimal("3"), "ly", 55_000, 0, 165_000, new BigDecimal("8.00"), 12_222);

    private final SepayStandIn sepay = new SepayStandIn();
    private final Map<String, String> settings = new HashMap<>(Map.of("environment", "sandbox", "sandbox-client-id", "shop", "sandbox-client-secret", SepayStandIn.SECRET));
    private SepayEInvoice plugin = plugin();

    private SepayEInvoice plugin() {
        SepayEInvoice p = new SepayEInvoice(sepay);
        p.start(new PluginContext() {
            @Override public String identity() { return "test@0"; }
            @Override public Map<String, String> config() {
                return Map.of("sandbox-url", "https://sandbox", "production-url", "https://production", "consumer", "Bán cho người tiêu dùng", "quota-words", "hạn mức, hạn ngạch",
                        "returned", "phiếu {receipt}: {series} {number} {date}");
            }
            @Override public Map<String, String> settings() { return settings; }
            @Override public Messages messages() { return (message, locale) -> message.code() + " " + message.params(); }
            @Override public System.Logger log() { return System.getLogger("test"); }
            @Override public PartnerHttp http() { return sepay; }
        });
        return p;
    }

    private Receipt receipt(String id, TaxMethod method, Buyer buyer, Line... lines) {
        long total = 0;
        long tax = 0;
        for (Line l : lines) { total += l.net(); tax += l.tax(); }
        return new Receipt(id, "K1-" + id, OffsetDateTime.ofInstant(sepay.now, SepayEInvoice.VIETNAM), null, new Seller("Quán", "0101234567", "Hà Nội"), new Store("S1", "Quán", "Hà Nội"), "K1",
                buyer, "VND", method, List.of(lines), 0, total, tax, List.of(new Payment("Cash", total)), false, there());
    }

    /** Where the platform is told that calls go. */
    private String there() {
        try {
            return plugin.destination().id();
        } catch (RetryLaterException e) {
            return "nowhere";   // the platform does not call then
        }
    }

    private Receipt latte(String id) { return receipt(id, TaxMethod.DEDUCTION, null, LATTE); }

    private static Earlier after(Invoice answer) { return new Earlier(answer.tracking(), null); }

    private OffsetDateTime now() { return OffsetDateTime.ofInstant(sepay.now, SepayEInvoice.VIETNAM); }

    private Invoice issued(Receipt r) {
        Invoice accepted = plugin.issue(r);
        assertEquals(Status.PROCESSING, accepted.status());
        sepay.work();
        return plugin.resume(r, null, after(accepted));
    }

    private static String code(Class<? extends RuntimeException> type, Executable call) { return ((Localized) assertThrows(type, call)).localized().code().replace("retail-einvoice-sepay.", ""); }

    @Test
    void aSaleIsAcceptedFirstAndIssuedLaterWithTheAmountsOfTheReceipt() {
        Receipt r = latte("r1");
        Invoice accepted = plugin.issue(r);
        assertEquals("request:request-1", accepted.tracking());
        assertEquals(Status.PROCESSING, plugin.resume(r, null, after(accepted)).status());
        sepay.work();
        assertEquals(new Invoice(Status.ISSUED, "1C26TSE", "1", "M1-26-ABCDE-00000000001", "https://pdf/r1", r.time()), plugin.resume(r, null, after(accepted)));
        assertEquals(1, sepay.sends());
        assertEquals("{\"template_code\":\"1\",\"invoice_series\":\"C26TSE\",\"issued_date\":\"2026-12-25 10:00:00\",\"currency\":\"VND\",\"provider_account_id\":\"ACC\","
                + "\"reference_code\":\"r1\",\"payment_method\":\"TM\",\"is_draft\":false,\"buyer\":{\"type\":\"personal\",\"name\":\"Bán cho người tiêu dùng\"},"
                + "\"items\":[{\"line_number\":1,\"line_type\":1,\"item_code\":\"LATTE\",\"item_name\":\"Cà phê sữa (Lớn)\",\"unit\":\"ly\",\"quantity\":3,"
                + "\"unit_price\":50926,\"tax_rate\":8,\"tax_amount\":12222}],\"total_amount\":165000}", Json.write(sepay.sent.getFirst()));
        assertTrue(sepay.calls.stream().allMatch(c -> c.startsWith("https://sandbox/")), sepay.calls.toString());
    }

    @Test
    void discountsFractionsAndExemptLinesAddUpToTheReceipt() {
        Line discounted = new Line("TEA", "Trà", new BigDecimal("7"), "ly", 33_000, 10_001, 220_999, new BigDecimal("8"), 16_370);
        Line weighed = new Line("CHERRY", "Cherry", new BigDecimal("0.35"), "kg", 120_000, 0, 42_000, new BigDecimal("8"), 3_111);
        Line exempt = new Line("BOOK", "Sách", BigDecimal.ONE, null, 50_000, 0, 50_000, null, 0);
        Line free = new Line("CAKE", "Bánh", new BigDecimal("3"), null, 20_000, 60_000, 0, new BigDecimal("8"), 0);
        assertNull(issued(receipt("r1", TaxMethod.DEDUCTION, null, discounted, weighed, exempt, free)).remark());   // the stand-in adds up like SePay
        assertEquals("-2 0", Json.text(Json.list(sepay.sent.getFirst(), "items").get(2), "tax_rate") + " " + Json.text(Json.list(sepay.sent.getFirst(), "items").get(2), "tax_amount"));

        Invoice direct = issued(receipt("r2", TaxMethod.DIRECT, null, new Line("TEA", "Trà", new BigDecimal("2"), "ly", 33_000, 6_000, 60_000, null, 0)));
        assertEquals("2C26TSE", direct.series());
        assertNull(direct.remark());
        assertEquals("{\"line_number\":1,\"line_type\":1,\"item_code\":\"TEA\",\"item_name\":\"Trà\",\"unit\":\"ly\",\"quantity\":2,\"unit_price\":33000,\"discount_amount\":6000}",
                Json.write(Json.list(sepay.sent.get(1), "items").getFirst()));
    }

    @Test
    void whatTheServiceCannotExpressIsRefusedAndNeverRounded() {
        assertEquals("quantity-too-fine", code(InvalidArgumentException.class, () -> plugin.issue(receipt("r1", TaxMethod.DEDUCTION, null,
                new Line("CHERRY", "Cherry", new BigDecimal("0.125"), "kg", 120_000, 0, 15_000, new BigDecimal("8"), 1_111)))));
        assertEquals("rate-unknown", code(InvalidArgumentException.class, () -> plugin.issue(receipt("r1", TaxMethod.DEDUCTION, null,
                new Line("TEA", "Trà", BigDecimal.ONE, "ly", 107_000, 0, 107_000, new BigDecimal("7"), 7_000)))));
        assertEquals(0, sepay.sends());
        assertEquals(Status.PROCESSING, plugin.issue(receipt("r1", TaxMethod.DEDUCTION, null,
                new Line("TEA", "Trà", new BigDecimal("1.500"), "ly", 10_000, 0, 15_000, new BigDecimal("8"), 1_111))).status());
    }

    @Test
    void aSaleOfAnotherDayIsRefusedButOneThatWasSentInTimeIsFollowed() {
        Receipt r = latte("r1");
        Invoice accepted = plugin.issue(r);
        sepay.work();
        Receipt late = latte("r2");
        sepay.now = sepay.now.plus(Duration.ofDays(1));
        assertEquals("another-day", code(InvalidArgumentException.class, () -> plugin.issue(late)));
        assertEquals(Status.ISSUED, plugin.resume(r, null, after(accepted)).status());
        sepay.now = sepay.now.minus(Duration.ofDays(2));
        assertEquals("not-yet-that-day", code(RetryLaterException.class, () -> plugin.issue(late)));
        assertEquals(1, sepay.sends());
    }

    @Test
    void aRequestWhoseAnswerWasLostIsNotRepeatedWhileItMayBeWorkedOn() {
        Receipt r = latte("r1");
        sepay.loseAnswer = true;
        OffsetDateTime sent = now();
        assertThrows(IllegalStateException.class, () -> plugin.issue(r));
        plugin = plugin();   // on another pod
        Invoice waits = plugin.resume(r, null, new Earlier(null, sent));
        assertEquals("lost:" + sent, waits.tracking());
        assertNotNull(waits.remark());
        sepay.now = sepay.now.plus(Duration.ofMinutes(119));
        assertEquals(waits.tracking(), plugin.resume(r, null, after(waits)).tracking());
        sepay.work();
        assertEquals(Status.ISSUED, plugin.resume(r, null, after(waits)).status());
        assertEquals(1, sepay.sends());
    }

    @Test
    void aRequestThatWasNeverAnsweredIsLeftToAPersonAndNotSentAgain() {
        Receipt r = latte("r1");
        sepay.loseAnswer = true;
        OffsetDateTime sent = now();
        assertThrows(IllegalStateException.class, () -> plugin.issue(r));
        Invoice waits = plugin.resume(r, null, new Earlier(null, sent));
        sepay.now = sepay.now.plus(SepayEInvoice.LONGEST_WORK);
        // Another call since then got no answer either: it may have been the one that sent.
        assertEquals("lost:" + now(), plugin.resume(r, null, new Earlier(waits.tracking(), now())).tracking());
        Invoice open = plugin.resume(r, null, after(waits));
        assertEquals("UNCLEAR look-up retail-einvoice-sepay.unanswered", open.status() + " " + open.tracking() + " " + open.remark().code());
        // SePay may have made one that it does not find, so not even days later is it asked for another one.
        sepay.now = sepay.now.plus(Duration.ofDays(3));
        assertEquals("UNCLEAR look-up null", said(plugin.resume(r, null, after(open))));
        assertEquals(1, sepay.sends());
        sepay.now = sepay.now.minus(Duration.ofDays(3));
        sepay.work();
        assertEquals(Status.ISSUED, plugin.resume(r, null, after(open)).status());
    }

    private static String said(Invoice i) { return i.status() + " " + i.tracking() + " " + (i.remark() == null ? null : i.remark().code()); }

    @Test
    void anInvoiceThatSepaySaysItMadeAndNeverFindsIsLeftToAPerson() {
        Receipt r = latte("r1");
        Invoice accepted = plugin.issue(r);
        sepay.work();
        Map<String, Object> hidden = sepay.invoices.remove("r1");
        Invoice waits = plugin.resume(r, null, after(accepted));
        assertEquals("PROCESSING made:" + now() + " null", said(waits));
        sepay.now = sepay.now.plus(SepayEInvoice.LONGEST_WORK).minusSeconds(1);
        assertEquals(said(waits), said(plugin.resume(r, null, after(waits))));   // the time counts from the first look
        sepay.now = sepay.now.plusSeconds(1);
        Invoice open = plugin.resume(r, null, after(waits));
        assertEquals("UNCLEAR look-up retail-einvoice-sepay.taken", said(open));
        sepay.invoices.put("r1", hidden);
        assertEquals(Status.ISSUED, plugin.resume(r, null, after(open)).status());
        assertEquals(1, sepay.sends());
    }

    @Test
    void anInvoiceThatTheTaxAuthorityNeverAcceptsIsLeftToAPerson() {
        sepay.providerStatus = "5";
        sepay.taxCode = null;
        Receipt r = latte("r1");
        Invoice waits = issued(r);
        assertEquals("PROCESSING made:" + now() + " retail-einvoice-sepay.not-accepted", said(waits));
        sepay.now = sepay.now.plus(SepayEInvoice.LONGEST_WORK);
        Invoice open = plugin.resume(r, null, after(waits));
        assertEquals("UNCLEAR look-up retail-einvoice-sepay.never-accepted", said(open));
        assertEquals(said(open), said(plugin.resume(r, null, after(open))));
        sepay.invoices.get("r1").put("provider_status", "4");
        assertEquals(Status.ISSUED, plugin.resume(r, null, after(open)).status());
        assertEquals(1, sepay.sends());
    }

    @Test
    void anInvoiceThatNamesAnotherBuyerIsReported() {
        Buyer company = new Buyer("Công ty An", "0312345678", null, null);
        issued(receipt("r1", TaxMethod.DEDUCTION, company, LATTE));
        issued(receipt("r2", TaxMethod.DEDUCTION, null, LATTE));
        issued(receipt("r3", TaxMethod.DEDUCTION, new Buyer(null, "001234567890", null, null), LATTE));
        // One made before the buyer was corrected turns up when it is sent again.
        for (Object[] c : new Object[][] {{"r1", company, null}, {"r1", new Buyer(" công  TY an ", "03123 45678", null, null), null}, {"r1", new Buyer("Công ty Bình", "0312345678", null, null), "other-buyer"},
                {"r1", new Buyer("Công ty An", "0398765432", null, null), "other-buyer"}, {"r1", new Buyer("Công ty An", null, null, null), "other-buyer"}, {"r1", null, "other-buyer"},
                {"r2", null, null}, {"r2", company, "other-buyer"}, {"r3", new Buyer(null, "001234567890", null, null), null}, {"r3", null, "other-buyer"}}) {
            Invoice found = plugin.issue(receipt((String) c[0], TaxMethod.DEDUCTION, (Buyer) c[1], LATTE));
            assertEquals(c[2] == null ? "null" : "retail-einvoice-sepay." + c[2], String.valueOf(found.remark() == null ? null : found.remark().code()), c[0] + " " + c[1]);
            if (c[2] != null) assertTrue(!found.remark().text().contains("Công ty"), found.remark().text());   // that is personal
        }
        // Without a word about the buyer only a receipt that has one is reported; with wrong amounts both are.
        sepay.invoices.values().forEach(i -> i.remove("buyer"));
        assertNull(plugin.issue(receipt("r2", TaxMethod.DEDUCTION, null, LATTE)).remark());
        assertEquals("retail-einvoice-sepay.buyer-missing", plugin.issue(receipt("r1", TaxMethod.DEDUCTION, company, LATTE)).remark().code());
        sepay.invoices.get("r1").putAll(Map.of("total_amount", 1, "buyer", Map.of("name", "Công ty Bình", "tax_code", "0312345678")));
        Remark both = plugin.issue(receipt("r1", TaxMethod.DEDUCTION, company, LATTE)).remark();
        assertEquals("retail-einvoice-sepay.differs", both.code());
        assertTrue(both.text().contains(". ") && !both.text().contains("0312345678"), both.text());
    }

    @Test
    void anInvoiceThatExistsIsFoundInsteadOfMadeAgain() {
        Receipt r = latte("r1");
        Invoice first = issued(r);
        plugin = plugin();
        assertEquals(first, plugin.issue(r));
        assertEquals(first, plugin.resume(r, null, new Earlier(null, now())));
        assertEquals(1, sepay.sends());
        // Taken, but not to be found yet.
        sepay.refuse = new Object[] {409, "EINVOICE_DOCUMENT_EXISTED"};
        assertEquals("PROCESSING made:" + now() + " null", said(plugin.issue(latte("r2"))));
    }

    @Test
    void whateverFailsInTheBackgroundIsLeftToAPersonAndNotSentAgain() {
        // None of them says for sure that no invoice was made; the first two say that nobody knows, in two ways of writing.
        String said = "Hệ thống chưa xác nhận được kết quả phát hành với nhà cung cấp hóa đơn";
        int n = 0;
        for (String cause : List.of(said, java.text.Normalizer.normalize(said, java.text.Normalizer.Form.NFD), "CHƯA XÁC NHẬN", "Mã số thuế không hợp lệ", "Lỗi mới", "Hết hạn mức")) {
            Receipt r = latte("f" + ++n);
            Invoice accepted = plugin.issue(r);
            sepay.fail = cause;
            sepay.work();
            Invoice open = plugin.resume(r, null, after(accepted));
            assertEquals("UNCLEAR look-up", open.status() + " " + open.tracking(), cause);
            assertTrue(open.remark().code().endsWith(".unconfirmed") && open.remark().text().contains(cause), open.toString());
            Invoice still = plugin.resume(r, null, new Earlier(open.tracking(), now().minusDays(3)));
            assertEquals("UNCLEAR look-up null", still.status() + " " + still.tracking() + " " + still.remark());   // what there is to do has been said
            assertEquals(n, sepay.sends());
        }
        Receipt r = latte("r1");
        Invoice open = Invoice.unclear("look-up", null);
        assertEquals(n, sepay.sends());
        sepay.fail = null;
        sepay.invoices.put("r1", Map.of("status", "issued", "invoice_number", "77", "invoice_series", "C26TSE", "issued_date", "2026-12-25"));   // SePay has found it
        assertEquals("77", plugin.resume(r, null, after(open)).number());
    }

    @Test
    void aRequestThatSepayGaveACodeForAndNoLongerKnowsIsNotTakenForLost() {
        Receipt r = latte("r1");
        Invoice accepted = plugin.issue(r);
        sepay.forgetEverything();
        Invoice open = plugin.resume(r, null, after(accepted));
        assertEquals("UNCLEAR look-up", open.status() + " " + open.tracking());
        sepay.now = sepay.now.plus(SepayEInvoice.LONGEST_WORK);
        assertEquals(Status.UNCLEAR, plugin.resume(r, null, after(open)).status());
        assertEquals(1, sepay.sends());
    }

    @Test
    void whereCallsGoChangesWithTheEnvironmentAndTheAccessButNotWithTheSecret() {
        String sandbox = plugin.destination().id();
        assertTrue(plugin.destination().test());
        assertTrue(!sandbox.contains("shop") && sandbox.startsWith("sandbox:"), sandbox);
        settings.put("sandbox-client-secret", "renewed-secret");
        assertEquals(sandbox, plugin.destination().id());
        settings.put("sandbox-client-id", "other");
        assertTrue(!sandbox.equals(plugin.destination().id()));
        settings.putAll(Map.of("environment", "production", "production-client-id", "shop", "production-client-secret", SepayStandIn.SECRET));
        assertTrue(!plugin.destination().test() && plugin.destination().id().startsWith("production:"), plugin.destination().toString());

        // Between the question and the call somebody changes it.
        settings.put("sandbox-client-id", "shop");
        settings.put("sandbox-client-secret", SepayStandIn.SECRET);
        Receipt real = latte("r1");
        settings.put("environment", "sandbox");
        assertEquals("settings-changed", code(RetryLaterException.class, () -> plugin.issue(real)));
        assertEquals("settings-changed", code(RetryLaterException.class, () -> plugin.resume(real, null, new Earlier("request:1", null))));
        assertEquals(List.of(), sepay.calls);
    }

    @Test
    void aRequestThatFailedForWantOfQuotaGoesOutAgainAfterToppingUp() {
        Receipt r = latte("r1");
        Invoice accepted = plugin.issue(r);
        sepay.fail = "Đã dùng hết HẠN MỨC hóa đơn";
        sepay.quota = "0";
        sepay.work();
        Invoice waits = plugin.resume(r, null, after(accepted));
        assertEquals("PROCESSING no-quota", waits.status() + " " + waits.tracking());
        assertTrue(waits.remark().code().endsWith(".quota"), waits.toString());
        assertEquals("quota", code(RetryLaterException.class, () -> plugin.resume(r, null, after(waits))));
        sepay.now = sepay.now.plus(Duration.ofMinutes(11));
        assertEquals("quota", code(RetryLaterException.class, () -> plugin.resume(r, null, after(waits))));   // asked anew, and still nothing left
        assertEquals(1, sepay.sends());
        sepay.now = sepay.now.plus(Duration.ofMinutes(11));
        sepay.quota = "50";
        sepay.fail = null;
        Invoice again = plugin.resume(r, null, after(waits));
        assertEquals("request:request-2", again.tracking());
        sepay.work();
        assertEquals(Status.ISSUED, plugin.resume(r, null, after(again)).status());
    }

    @Test
    void nothingIsSentWithoutQuotaAndPlentyOfItIsNotAskedForEachTime() {
        sepay.quota = "0";
        assertEquals("quota", code(RetryLaterException.class, () -> plugin.issue(latte("r1"))));
        assertEquals(0, sepay.sends());
        sepay.now = sepay.now.plus(Duration.ofMinutes(11));
        sepay.quota = "101";
        sepay.usageCalls = 0;
        for (int i = 0; i < 6; i++) plugin.issue(latte("q" + i));
        assertEquals(6, sepay.sends());
        assertEquals(3, sepay.usageCalls);   // every other time: at 100 it is scarce enough to ask again
        sepay.quota = null;
        plugin.issue(latte("r2"));   // when it does not say, the request itself has to tell
        assertEquals(7, sepay.sends());
    }

    @Test
    void afterSilenceTheOthersDoNotWaitForItAsWell() {
        sepay.down = true;
        assertEquals("unreachable", code(RetryLaterException.class, () -> plugin.issue(latte("r1"))));
        sepay.down = false;
        assertEquals("unreachable", code(RetryLaterException.class, () -> plugin.issue(latte("r2"))));
        assertEquals(0, sepay.tokens);
        sepay.now = sepay.now.plus(Duration.ofSeconds(21));
        assertEquals(Status.PROCESSING, plugin.issue(latte("r2")).status());
    }

    @Test
    void aReferenceThatStaysTakenWithoutAnInvoiceIsLeftToAPerson() {
        Receipt r = latte("r1");
        sepay.refuse = new Object[] {409, "EINVOICE_DOCUMENT_EXISTED"};
        Invoice lost = plugin.issue(r);
        sepay.now = sepay.now.plus(SepayEInvoice.LONGEST_WORK);
        Invoice open = plugin.resume(r, null, after(lost));
        assertEquals("UNCLEAR look-up", open.status() + " " + open.tracking());
        assertTrue(open.remark().code().endsWith(".taken"), open.toString());
    }

    @Test
    void onlyAnswersKnownToHaveMadeNoInvoiceAreRefusals() {
        for (Object[] known : new Object[][] {{422, "REGISTRATION_NOT_TAX_APPROVED"}, {400, "VALIDATION_ERROR"}, {400, "SELLER_STORE_INACTIVE"}, {422, "INVOICE_DATE_BEFORE_TAX_APPROVAL"}}) {
            sepay.refuse = known;
            InvalidArgumentException refused = assertThrows(InvalidArgumentException.class, () -> plugin.issue(latte("r1")));
            assertTrue(refused.localized().params().containsValue(known[1]), refused.localized().params().toString());
        }
        sepay.refuse = new Object[] {429, "TOO_MANY"};
        assertEquals("busy", code(RetryLaterException.class, () -> plugin.issue(latte("r1"))));
        for (Object[] unknown : new Object[][] {{500, "INTERNAL"}, {422, "SOMETHING_NEW"}, {403, null}, {500, null}}) {
            sepay.refuse = unknown;
            Invoice open = plugin.issue(latte("r1"));
            assertEquals("UNCLEAR look-up", open.status() + " " + open.tracking());
            assertTrue(open.remark().code().endsWith(".unknown-answer"), open.toString());
        }
        sepay.refuse = new Object[] {502, null};   // SePay has not answered at all
        assertEquals("failed", code(io.astra.spi.i18n.LocalizedException.class, () -> plugin.issue(latte("r1"))));
        assertEquals(0, sepay.sends());
        sepay.down = true;
        assertEquals("unreachable", code(RetryLaterException.class, () -> plugin.issue(latte("r1"))));
    }

    @Test
    void invoicesWaitForAnAccountThatCannotIssueAndGoOutByThemselvesAfterwards() {
        for (String[] error : new String[][] {{"QUOTA_HAS_BEEN_USERD_UP", "quota"}, {"REGISTRATION_NOT_COMPLETE", "account-blocked"}, {"BILLING_IS_UNPAID", "account-blocked"}}) {
            sepay.refuse = new Object[] {500, error[0]};
            assertEquals(error[1], code(RetryLaterException.class, () -> plugin.issue(latte("r1"))));
            sepay.calls.clear();
            for (String other : List.of("r1", "r2")) assertEquals(error[1], code(RetryLaterException.class, () -> plugin.issue(latte(other))));
            assertEquals(List.of(), sepay.calls);   // told once is enough
            sepay.now = sepay.now.plus(Duration.ofMinutes(11));
        }
        assertEquals(Status.PROCESSING, plugin.issue(latte("r1")).status());
        assertEquals(1, sepay.sends());
    }

    @Test
    void anInvoiceCarriesAnotherDateOnlyWhenSomebodyHasDecidedSo() {
        Receipt r = latte("r1");
        sepay.now = sepay.now.plus(Duration.ofDays(7));   // in the next year, which has its own symbol
        sepay.templates = List.of(SepayStandIn.template("1", "C27TSE"));
        assertEquals("another-day", code(InvalidArgumentException.class, () -> plugin.issue(on(r, LocalDate.of(2026, 12, 31)))));
        assertEquals("another-day", code(InvalidArgumentException.class, () -> plugin.issue(r)));
        Receipt decided = on(r, LocalDate.of(2027, 1, 1));
        Invoice accepted = plugin.issue(decided);
        assertEquals("2027-01-01 10:00:00 C27TSE", Json.text(sepay.sent.getFirst(), "issued_date") + " " + Json.text(sepay.sent.getFirst(), "invoice_series"));
        sepay.work();
        assertEquals("2027-01-01T00:00+07:00", plugin.resume(decided, null, after(accepted)).issuedAt().toString());
    }

    private static Receipt on(Receipt r, LocalDate date) {
        return new Receipt(r.id(), r.number(), r.time(), date, r.seller(), r.store(), r.register(), r.buyer(), r.currency(), r.taxMethod(), r.lines(), r.discount(), r.total(), r.tax(), r.payments(), r.trial(), r.destination());
    }

    @Test
    void anInvoiceThatWouldDifferFromItsReceiptIsNotAskedFor() {
        Receipt r = latte("r1");
        for (long[] wrong : new long[][] {{165_001, 12_222}, {165_000, 12_221}}) {
            Receipt differs = new Receipt(r.id(), r.number(), r.time(), null, r.seller(), r.store(), r.register(), null, "VND", r.taxMethod(), r.lines(), 0, wrong[0], wrong[1], r.payments(), false, r.destination());
            assertEquals("not-exact", code(InvalidArgumentException.class, () -> plugin.issue(differs)));
        }
        assertEquals(0, sepay.sends());
        // Prices, quantities and discounts that do not come out even agree nevertheless.
        java.util.Random random = new java.util.Random(7);
        for (int i = 0; i < 300; i++) {
            BigDecimal quantity = BigDecimal.valueOf(1 + random.nextInt(50_000), 2);
            long net = 1 + random.nextInt(9_999_999);
            Line line = new Line("X", "X", quantity, "kg", 1, random.nextInt(100_000), net, new BigDecimal("8"), net * 8 / 108);
            Receipt odd = receipt("odd-" + i, TaxMethod.DEDUCTION, null, line);
            assertNull(issued(odd).remark());
        }
    }

    @Test
    void anInvoiceIsIssuedOnceTheTaxAuthorityHasAcceptedIt() {
        sepay.providerStatus = "3";
        sepay.taxCode = null;
        Receipt r = latte("r1");
        Invoice open = issued(r);
        assertEquals("PROCESSING made:" + now() + " retail-einvoice-sepay.not-accepted", said(open));

        // A return has to wait for it as well.
        sepay.refuse = new Object[] {422, "INVALID_ORIGIN_INVOICE"};
        Original original = new Original("r1", "K1-r1", new Invoice(Status.ISSUED, "1C26TSE", "1", null, null, r.time()), 1);
        assertEquals("original-not-accepted", code(RetryLaterException.class, () -> plugin.correct(latte("r2"), original)));

        sepay.invoices.get("r1").putAll(Map.of("provider_status", "4", "tax_authority_code", "M1"));
        assertEquals("M1", plugin.resume(r, null, after(open)).authorityCode());
        sepay.refuse = new Object[] {422, "INVALID_ORIGIN_INVOICE"};
        assertEquals("refused", code(InvalidArgumentException.class, () -> plugin.correct(latte("r2"), original)));   // for another reason then
    }

    @Test
    void aReturnIsAnAdjustmentBelowZero() {
        Receipt sale = latte("r1");
        Invoice first = issued(sale);
        Receipt back = receipt("r2", TaxMethod.DEDUCTION, null, new Line("LATTE", "Cà phê sữa", BigDecimal.ONE, "ly", 55_000, 5_000, 50_000, new BigDecimal("8"), 3_704));
        Original original = new Original("r1", "K1-r1", first, 1);
        Invoice accepted = plugin.correct(back, original);
        assertTrue(sepay.calls.getLast().endsWith("/v1/invoices/adjust"), sepay.calls.getLast());
        assertEquals("{\"provider_account_id\":\"ACC\",\"original_invoice_reference_code\":\"r1\",\"adjustment_type\":\"decrease\",\"issued_date\":\"2026-12-25 10:00:00\","
                + "\"reference_code\":\"r2\",\"payment_method\":\"TM\",\"is_draft\":false,\"items\":[{\"line_number\":1,\"line_type\":1,\"item_code\":\"LATTE\",\"item_name\":\"Cà phê sữa\","
                + "\"unit\":\"ly\",\"quantity\":1,\"unit_price\":-50926,\"tax_rate\":8,\"discount_amount\":-4630,\"sub_amount\":-46296,\"tax_amount\":-3704,\"amount\":-50000}],"
                + "\"notes\":\"phiếu K1-r2: 1C26TSE 1 25/12/2026\",\"total_amount\":-50000}", Json.write(sepay.sent.get(1)));
        sepay.work();
        Invoice adjustment = plugin.resume(back, original, after(accepted));
        assertEquals("2 null", adjustment.number() + " " + adjustment.remark());
    }

    @Test
    void anInvoiceThatDiffersFromItsReceiptIsReported() {
        Receipt r = latte("r1");
        Invoice accepted = plugin.issue(r);
        sepay.work();
        sepay.invoices.get("r1").put("total_amount", "165001.00");
        Invoice issued = plugin.resume(r, null, after(accepted));
        assertEquals(Status.ISSUED, issued.status());
        assertTrue(issued.remark().code().endsWith(".differs") && issued.remark().text().contains("165001"), issued.toString());
    }

    @Test
    void anInvoiceWhoseAmountsSepayDoesNotSayIsReported() {
        Receipt r = latte("r1");
        Invoice accepted = plugin.issue(r);
        sepay.work();
        Map<String, Object> complete = Map.copyOf(sepay.invoices.get("r1"));
        for (String missing : List.of("total_amount", "tax_amount")) {
            sepay.invoices.get("r1").putAll(complete);
            sepay.invoices.get("r1").remove(missing);
            Invoice issued = plugin.resume(r, null, after(accepted));
            assertEquals(Status.ISSUED, issued.status());
            assertEquals("retail-einvoice-sepay.amounts-missing", issued.remark().code(), missing);
        }
        sepay.invoices.get("r1").putAll(complete);
        sepay.invoices.get("r1").remove("total_before_tax");   // the others say it
        assertNull(plugin.resume(r, null, after(accepted)).remark());

        Receipt direct = receipt("r2", TaxMethod.DIRECT, null, new Line("TEA", "Trà", BigDecimal.ONE, "ly", 30_000, 0, 30_000, null, 0));
        accepted = plugin.issue(direct);
        sepay.work();
        sepay.invoices.get("r2").remove("tax_amount");   // there is none
        assertNull(plugin.resume(direct, null, after(accepted)).remark());
    }

    @Test
    void aReturnThatWouldAddToTheSaleIsReported() {
        Original original = new Original("r1", "K1-r1", issued(latte("r1")), 1);
        Receipt back = latte("r2");
        Invoice accepted = plugin.correct(back, original);
        sepay.work();
        assertNull(plugin.resume(back, original, after(accepted)).remark());
        sepay.invoices.get("r2").putAll(Map.of("total_amount", 165_000, "tax_amount", 12_222, "total_before_tax", 152_778));
        Invoice issued = plugin.resume(back, original, after(accepted));
        assertEquals("ISSUED retail-einvoice-sepay.differs", issued.status() + " " + issued.remark().code());
        assertTrue(issued.remark().text().contains("total=-165000"), issued.toString());
    }

    @Test
    void aTokenIsReusedAndRenewedWhenItIsNoLongerTaken() {
        issued(latte("r1"));
        issued(latte("r2"));
        assertEquals(1, sepay.tokens);
        sepay.now = sepay.now.plus(Duration.ofHours(24));
        issued(latte("r3"));
        assertEquals(2, sepay.tokens);
        sepay.postJson("https://sandbox/v1/token", "", Map.of("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(("shop:" + SepayStandIn.SECRET).getBytes())));   // the old one is void
        issued(latte("r4"));
        assertEquals(4, sepay.tokens);
        assertEquals(4, sepay.sends());
    }

    @Test
    void theSecretIsInNoMessageAndProductionHasToBeChosen() {
        settings.put("sandbox-client-secret", "wrong-" + SepayStandIn.SECRET);
        RetryLaterException e = assertThrows(RetryLaterException.class, () -> plugin.issue(latte("r1")));
        assertTrue(!(e + " " + e.localized()).contains(SepayStandIn.SECRET), e.toString());
        assertEquals("u", new SepayAccess.Login("u", "id", SepayStandIn.SECRET, "", "").toString());

        for (String unset : new String[] {null, " "}) {
            settings.put("environment", unset);
            if (unset == null) settings.remove("environment");
            assertEquals("environment-missing", code(RetryLaterException.class, () -> plugin.destination()));
            assertEquals("environment-missing", code(RetryLaterException.class, () -> plugin.issue(latte("r1"))));
        }
        settings.put("environment", "production");
        assertEquals("setting-missing", code(RetryLaterException.class, () -> plugin.destination()));
        settings.putAll(Map.of("production-client-id", "shop", "production-client-secret", SepayStandIn.SECRET, "sandbox-client-secret", SepayStandIn.SECRET));
        plugin.issue(latte("r1"));
        assertTrue(sepay.calls.stream().allMatch(c -> c.startsWith("https://production/")), sepay.calls.toString());
        sepay.calls.clear();
        Receipt r = latte("r2");
        plugin.issue(new Receipt(r.id(), r.number(), r.time(), null, r.seller(), r.store(), r.register(), null, "VND", r.taxMethod(), r.lines(), 0, r.total(), r.tax(), r.payments(), true, null));
        assertTrue(sepay.calls.stream().allMatch(c -> c.startsWith("https://sandbox/")), sepay.calls.toString());   // a trial never makes an invoice that counts
        settings.put("environment", "live");
        assertEquals("setting-wrong", code(RetryLaterException.class, () -> plugin.destination()));
    }

    @Test
    void symbolsAndStoresComeFromTheAccount() {
        sepay.templates = List.of(SepayStandIn.template("1", "C25TSE"));
        assertEquals("no-series", code(RetryLaterException.class, () -> plugin.issue(latte("r1"))));
        sepay.now = sepay.now.plus(Duration.ofMinutes(11));
        sepay.templates = List.of(SepayStandIn.template("1", "C26TAA"), SepayStandIn.template("1", "C26TBB"));
        assertEquals("several-series", code(RetryLaterException.class, () -> plugin.issue(latte("r1"))));
        settings.put("sandbox-series", "C26TBB");
        sepay.stores = List.of(Map.of("xid", "X9", "code", "S9", "is_active", true), Map.of("xid", "X1", "code", "S1", "is_active", false));
        assertEquals("store-unknown", code(RetryLaterException.class, () -> plugin.issue(latte("r1"))));
        sepay.now = sepay.now.plus(Duration.ofMinutes(11));
        sepay.stores = List.of(Map.of("xid", "X1", "code", "S1", "is_active", true));
        plugin.issue(latte("r1"));
        assertEquals("C26TBB X1", Json.text(sepay.sent.getFirst(), "invoice_series") + " " + Json.text(sepay.sent.getFirst(), "seller_store_xid"));
    }

    @Test
    void noCompanyIsInvoicedAsAConsumerBecauseItsNameIsMissing() {
        for (String name : new String[] {null, " "}) {
            for (String code : List.of("0312345678", "0312345678-001")) {
                assertEquals("buyer-name-missing", code(InvalidArgumentException.class, () -> plugin.issue(receipt("r1", TaxMethod.DEDUCTION, new Buyer(name, code, "9 Lê Lợi", null), LATTE))));
            }
        }
        assertEquals(0, sepay.sends());
        plugin.issue(receipt("r1", TaxMethod.DEDUCTION, new Buyer("Công ty An", "0312345678-001", null, null), LATTE));
        assertEquals("Công ty An", Json.text(sepay.sent.getFirst(), "buyer", "legal_name"));
    }

    @Test
    void aBuyerWithATaxCodeIsACompanyUnlessItIsThatOfAPerson() {
        plugin.issue(receipt("r1", TaxMethod.DEDUCTION, new Buyer("Công ty An", "0312345678", "9 Lê Lợi", "an@example.com"), LATTE));
        plugin.issue(receipt("r2", TaxMethod.DEDUCTION, new Buyer(null, "001234567890", null, null), LATTE));
        assertEquals("{\"type\":\"company\",\"name\":\"Công ty An\",\"legal_name\":\"Công ty An\",\"tax_code\":\"0312345678\",\"address\":\"9 Lê Lợi\",\"email\":\"an@example.com\"}",
                Json.write(Json.at(sepay.sent.get(0), "buyer")));
        assertEquals("{\"type\":\"personal\",\"name\":\"Bán cho người tiêu dùng\",\"tax_code\":\"001234567890\"}", Json.write(Json.at(sepay.sent.get(1), "buyer")));
    }

    @Test
    void jsonIsReadAsItIsWritten() {
        String text = "{\"a\":[1,-2.50,true,null,\"x\\\"\\u00e9\\n\"],\"b\":{}}";
        assertEquals("{\"a\":[1,-2.50,true,null,\"x\\\"é\\u000a\"],\"b\":{}}", Json.write(Json.read(text)));
        for (String wrong : List.of("", "<html>", "{\"a\"", "{\"a\":1}x", "[1,", "\"\\u12", "[".repeat(100))) assertThrows(IllegalArgumentException.class, () -> Json.read(wrong), wrong);
    }
}
