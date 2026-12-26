package io.astra.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.astra.doctype.ledger.LedgerStore;
import io.astra.doctype.stock.StockLedgerStore;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.stock.StockLedger.Balance;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Closing a shift, its voucher in the general ledger, and sales that arrive after that; every amount worked out by hand. */
@QuarkusTest
class PosShiftCloseTest {

    private static final String AN = "u-an";
    private static final String BINH = "u-binh";
    private static final long OPENING = 500_000;

    @Inject DocumentStore store;
    @Inject StockLedgerStore stock;
    @Inject LedgerStore books;
    @Inject TenantTransactions tx;
    @Inject BusinessClock clock;
    @Inject ObjectMapper json;

    // --- A shop ---

    /**
     * WATER costs 4,000, BREAD 9,000 and BOOK 20,000, and 1,000 of each are in W1 on account 152. W2 is empty and on 156.
     * K1 and K2 sell from W1, K3 from W2. A cashier may close with a difference of 5,000, in store S2 with 1,000.
     */
    private void shop(String tenant) {
        TenantContext.run(tenant, () -> {
            store.insert("UoM", Map.of("code", "PC", "title", "Piece"), "fixture");
            store.insert("ItemGroup", Map.of("code", "G", "title", "Group"), "fixture");
            for (String item : List.of("WATER", "BREAD", "BOOK")) {
                store.insert("Item", Map.of("code", item, "title", item, "group", "G", "stock_unit", "PC", "stocked", true), "fixture");
            }
            for (String a : List.of("152 Asset", "156 Asset", "157 Asset", "1111 Asset", "1121 Asset", "5111 Income", "33311 Liability", "1381 Asset", "3381 Liability",
                    "632 Expense", "642 Expense", "331 Liability")) {
                String number = a.split(" ")[0];
                store.insert("Account", Map.of("account_number", number, "account_name", number, "root_type", a.split(" ")[1]), "fixture");
            }
            for (String n : List.of("1", "2")) {
                store.insert("Warehouse", Map.of("code", "W" + n, "title", "Warehouse " + n), "fixture");
                store.insert("Store", Map.of("code", "S" + n, "title", "Store " + n, "address", "x"), "fixture");
            }
            store.insert("InventoryAccounts", Map.of("inventory_account", "152", "cost_of_goods_sold", "632", "receipt_counterpart", "331", "issue_expense", "642",
                    "count_shortage", "1381", "count_surplus", "3381", "warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", "156"))), "fixture");
            store.insert("PosAccounts", posAccounts(), "fixture");
            register("K1", "S1", "W1");
            register("K2", "S1", "W1");
            register("K3", "S2", "W2");
            receive("W1", "WATER", 1000, 4000);
            receive("W1", "BREAD", 1000, 9000);
            receive("W1", "BOOK", 1000, 20_000);
        });
    }

    private static Map<String, Object> posAccounts() {
        return new HashMap<>(Map.of("cash", "1111", "bank", "1121", "revenue", "5111", "vat_payable", "33311", "cash_shortage", "1381", "cash_surplus", "3381",
                "difference_limit", 5000, "stores", List.of(Map.of("store", "S2", "difference_limit", 1000))));
    }

    private void register(String prefix, String shop, String warehouse) {
        store.insert("PosRegister", Map.of("receipt_prefix", prefix, "title", prefix, "store", shop, "warehouse", warehouse, "takes_vietqr", true,
                "device", "tablet-" + prefix), "fixture");
    }

    private void receive(String warehouse, String item, int qty, int cost) {
        store.submit("StockEntry", store.insert("StockEntry", Map.of("purpose", "Receipt", "warehouse", warehouse,
                "items", List.of(Map.of("item", item, "qty", qty, "unit", "PC", "unit_cost", cost))), "fixture").name()).orElseThrow();
    }

    private static Map<String, Object> opening(String register) {
        return new HashMap<>(Map.of("register", register, "device", "tablet-" + register, "opening_cash", OPENING));
    }

    private String shift(String tenant, String register, String cashier) {
        return TenantContext.call(tenant, () -> store.insert("PosShift", opening(register), cashier).name());
    }

    private Document shiftNow(String tenant, String shift) { return TenantContext.call(tenant, () -> store.get("PosShift", shift)).orElseThrow(); }

    private static ValidatableResponse count(String tenant, String shift, long cash) {
        return in(tenant).body("{\"counted_cash\":" + cash + "}").put("/api/doc/PosShift/" + shift).then();
    }

    private static Response submit(String tenant, String shift) { return in(tenant).post("/api/doc/PosShift/" + shift + "/submit"); }

    /** Counts and closes as the caller of the test. */
    private void close(String tenant, String shift, long cash) {
        count(tenant, shift, cash).statusCode(200);
        submit(tenant, shift).then().statusCode(200).body("docstatus", equalTo(1));
    }

    // --- Receipts ---

    /** Stores the menu as it is now, as a till does that asks for it, and returns its version. */
    private static String priceBook(String tenant) { return in(tenant).body("{}").post("/api/doc/PosPriceBook").then().statusCode(201).extract().path("name"); }

    /** The sale by a book that the server knows, so that it can confirm the price. */
    private static Map<String, Object> by(String book, Map<String, Object> sale) {
        sale.put("price_book", book);
        return sale;
    }

    /** {@code item quantity price-of-one vat-rate vat discount}; a rate of {@code -} is an item without VAT. */
    private static Map<String, Object> line(String text) {
        String[] p = text.split(" ");
        long discount = Long.parseLong(p[5]);
        Map<String, Object> line = new HashMap<>(Map.of("item", p[0], "quantity", Integer.parseInt(p[1]), "unit_price", Long.parseLong(p[2]), "discount", discount,
                "net", Long.parseLong(p[1]) * Long.parseLong(p[2]) - discount));
        if (!p[3].equals("-")) line.putAll(Map.of("tax_rate", Integer.parseInt(p[3]), "tax", Long.parseLong(p[4])));
        return line;
    }

    private static List<Map<String, Object>> paid(long cash, long bank) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (cash > 0) out.add(Map.of("method", "Cash", "amount", cash));
        if (bank > 0) out.add(Map.of("method", "VietQR", "amount", bank, "confirmed", true));
        return out;
    }

    private Map<String, Object> receipt(String tenant, String shift, int number) {
        Document s = shiftNow(tenant, shift);
        String day = LocalDate.parse(s.getString("business_date")).format(DateTimeFormatter.ofPattern("yyMMdd"));
        UUID random = UUID.randomUUID();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("receipt_id", new UUID(System.currentTimeMillis() << 16 | 0x7000 | random.getMostSignificantBits() & 0xfff, random.getLeastSignificantBits()).toString());
        r.put("receipt_number", "%s-%s-%04d".formatted(s.getString("register"), day, number));
        r.put("shift", shift);
        r.put("device_time", TenantContext.call(tenant, () -> clock.now()).toOffsetDateTime().toString());
        r.put("price_book", "none");
        return r;
    }

    private Map<String, Object> sale(String tenant, String shift, int number, long cash, long bank, String... lines) {
        Map<String, Object> r = receipt(tenant, shift, number);
        r.put("lines", Arrays.stream(lines).map(PosShiftCloseTest::line).toList());
        r.put("total", cash + bank);
        r.put("payments", paid(cash, bank));
        return r;
    }

    /** One bottle for 10,000 in cash, 741 of it VAT, that cost 4,000. */
    private Map<String, Object> water(String tenant, String shift, int number) { return sale(tenant, shift, number, 10_000, 0, "WATER 1 10000 8 741 0"); }

    /** Gives back one piece of the original's first line for each entry of {@code restock}. */
    private Map<String, Object> giveBack(String tenant, String shift, int number, Document original, long cash, long bank, boolean... restock) {
        Map<String, Object> r = receipt(tenant, shift, number);
        Document.Row of = original.rows("lines").getFirst();
        List<Map<String, Object>> lines = new ArrayList<>();
        for (boolean back : restock) lines.add(Map.of("item", of.getString("item"), "original_line", of.id(), "quantity", 1, "restock", back));
        r.putAll(Map.of("kind", "Return", "original", original.name(), "lines", lines, "payments", paid(cash, bank)));
        return r;
    }

    private static Map<String, Object> late(Map<String, Object> sale) {
        Map<String, Object> out = new LinkedHashMap<>(sale);
        out.put("late", true);
        return out;
    }

    private static RequestSpecification in(String tenant) { return given().header("X-Astra-Tenant", tenant).contentType("application/json"); }

    private String text(Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private Response send(String tenant, Map<String, Object> sale) {
        return in(tenant).header("Idempotency-Key", sale.get("receipt_id")).body(text(sale)).post("/api/doc/PosSale?submit=true");
    }

    private Document sold(String tenant, Map<String, Object> sale) {
        Response r = send(tenant, sale);
        assertEquals(201, r.statusCode(), r.asString());
        return TenantContext.call(tenant, () -> store.get("PosSale", (String) sale.get("receipt_id"))).orElseThrow();
    }

    private void refused(String tenant, Map<String, Object> sale, String code) {
        send(tenant, sale).then().statusCode(422).body("details.code", contains(code));
    }

    // --- The books ---

    private static String plain(Object number) {
        BigDecimal n = new BigDecimal(number.toString()).stripTrailingZeros();
        return n.scale() < 0 ? n.setScale(0).toPlainString() : n.toPlainString();
    }

    /** {@code account debit|credit amount} of every entry, by account. */
    private List<String> voucher(String tenant, String name) {
        return TenantContext.call(tenant, () -> books.entries(name, null, 1000)).stream().map(e -> {
            boolean debit = ((BigDecimal) e.get("debit")).signum() > 0;
            return e.get("account") + (debit ? " debit " : " credit ") + plain(e.get(debit ? "debit" : "credit"));
        }).sorted().toList();
    }

    private Set<String> datesOf(String tenant, String name) {
        Set<String> dates = new HashSet<>();
        for (Map<String, Object> e : TenantContext.call(tenant, () -> books.entries(name, null, 1000))) dates.add(e.get("posting_date").toString());
        return dates;
    }

    private String balance(String tenant, String account) { return plain(TenantContext.call(tenant, () -> books.balance(account, null))); }

    /** All accounts together are zero, and each inventory account is worth what the stock in its warehouse is. */
    private void assertBooksAgree(String tenant) {
        TenantContext.run(tenant, () -> {
            BigDecimal sum = BigDecimal.ZERO;
            for (Map<String, Object> row : books.trialBalance()) sum = sum.add((BigDecimal) row.get("balance"));
            assertEquals("0", plain(sum));
            Map.of("W1", "152", "W2", "156").forEach((warehouse, account) -> assertEquals(
                    plain(stock.balances(warehouse).stream().map(Balance::value).reduce(BigDecimal.ZERO, BigDecimal::add)), plain(books.balance(account, null)), account));
        });
    }

    private static void figures(Document shift, String... expected) {
        for (String e : expected) {
            String[] p = e.split(" ");
            assertEquals(p[1], shift.get(p[0]) == null ? "null" : p[1].matches("true|false") ? shift.getString(p[0]) : plain(shift.get(p[0])), p[0]);
        }
    }

    // --- The voucher of a shift ---

    /**
     * Four sales and two returns.
     * <pre>
     *                                  total     VAT    cash    bank    cost
     * 3 WATER at 10,000, 8 %          30,000   2,222  30,000          12,000
     * 2 BREAD at 21,000, 5 %          42,000   2,000          42,000  18,000
     * 1 BOOK at 30,000 less 3,000     27,000       0   7,000  20,000  20,000
     * 5 WATER at 10,000 less 5,000    45,000   3,333  45,000          20,000
     * 2 WATER back, one restocked    -20,000  -1,481 -20,000          -4,000
     * 1 BREAD back, thrown away      -21,000  -1,000         -21,000       0
     *                                103,000   5,074  62,000  41,000  66,000
     * </pre>
     */
    private void sellAndReturn(String tenant, String shift, boolean vat) {
        String at8 = vat ? "8 " : "- ";
        String at5 = vat ? "5 " : "- ";
        Document water = sold(tenant, sale(tenant, shift, 1, 30_000, 0, "WATER 3 10000 " + at8 + "2222 0"));
        Document bread = sold(tenant, sale(tenant, shift, 2, 0, 42_000, "BREAD 2 21000 " + at5 + "2000 0"));
        sold(tenant, sale(tenant, shift, 3, 7_000, 20_000, "BOOK 1 30000 - 0 3000"));
        sold(tenant, sale(tenant, shift, 4, 45_000, 0, "WATER 5 10000 " + at8 + "3333 5000"));
        sold(tenant, giveBack(tenant, shift, 5, water, 20_000, 0, true, false));
        sold(tenant, giveBack(tenant, shift, 6, bread, 0, 21_000, false));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-voucher/store-manager")
    void aShiftPostsWhatItsReceiptsSay() {
        shop("close-voucher");
        String shift = shift("close-voucher", "K1", AN);
        sellAndReturn("close-voucher", shift, true);
        in("close-voucher").body(text(water("close-voucher", shift, 7))).post("/api/doc/PosSale").then().statusCode(201);   // never submitted
        assertEquals(List.of(), voucher("close-voucher", shift));
        close("close-voucher", shift, OPENING + 62_000 - 2_000);   // 2,000 are missing

        // revenue: 103,000 - 5,074 = 97,926; cash: 62,000 - 2,000 = 60,000
        assertEquals(List.of("1111 debit 60000", "1121 debit 41000", "1381 debit 2000", "152 credit 66000", "33311 credit 5074", "5111 credit 97926", "632 debit 66000"),
                voucher("close-voucher", shift));
        Document closed = shiftNow("close-voucher", shift);
        figures(closed, "expected_cash 562000", "counted_cash 560000", "first_count 560000", "cash_difference -2000", "sales_count 4", "sales_total 144000",
                "returns_count 2", "returns_total 41000", "cash_total 62000", "vietqr_total 41000", "stock_open 0", "drafts 1", "needs_review true");
        assertEquals(AN, closed.getString("closed_by"));
        assertBooksAgree("close-voucher");
        assertEquals("pos.shift.no-cancel", TenantContext.call("close-voucher", () -> assertThrows(DocValidationException.class, () -> store.cancel("PosShift", shift))).messages().getFirst().code());
        shift("close-voucher", "K1", AN);   // the register is free again
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-direct/store-manager")
    void withoutVatOnTheReceiptsThereIsNoneInTheVoucher() {
        shop("close-direct");
        TenantContext.run("close-direct", () -> store.insert("Company", Map.of("legal_name", "Shop", "tax_code", "0100000000", "address", "x", "tax_method", "Direct"), "fixture"));
        String shift = shift("close-direct", "K1", AN);
        sellAndReturn("close-direct", shift, false);
        close("close-direct", shift, OPENING + 62_000);
        assertEquals(List.of("1111 debit 62000", "1121 debit 41000", "152 credit 66000", "5111 credit 103000", "632 debit 66000"), voucher("close-direct", shift));
        figures(shiftNow("close-direct", shift), "cash_difference 0", "drafts 0", "prices_to_check 4", "needs_review true");   // these sales name no price book
        assertBooksAgree("close-direct");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-refunds/store-manager")
    void moreGivenBackThanSoldTurnsTheVoucherRound() {
        shop("close-refunds");
        String first = shift("close-refunds", "K1", AN);
        Document original = sold("close-refunds", sale("close-refunds", first, 1, 30_000, 0, "WATER 3 10000 8 2222 0"));
        close("close-refunds", first, OPENING + 30_000);
        String second = shift("close-refunds", "K1", AN);
        sold("close-refunds", giveBack("close-refunds", second, 2, original, 20_000, 0, true, true));
        close("close-refunds", second, OPENING - 20_000);
        assertEquals(List.of("1111 credit 20000", "152 debit 8000", "33311 debit 1481", "5111 debit 18519", "632 credit 8000"), voucher("close-refunds", second));
        figures(shiftNow("close-refunds", second), "expected_cash 480000", "cash_difference 0", "sales_count 0", "sales_total 0", "returns_total 20000", "cash_total -20000");
        assertBooksAgree("close-refunds");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-empty/cashier")
    void anEmptyShiftPostsNothingUnlessCashDiffers() {
        shop("close-empty");
        String empty = shift("close-empty", "K1", AN);
        close("close-empty", empty, OPENING);
        assertEquals(List.of(), voucher("close-empty", empty));
        figures(shiftNow("close-empty", empty), "expected_cash 500000", "cash_difference 0", "sales_count 0", "needs_review false");
        String more = shift("close-empty", "K1", AN);
        close("close-empty", more, OPENING + 5_000);
        assertEquals(List.of("1111 debit 5000", "3381 credit 5000"), voucher("close-empty", more));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-stock/store-manager")
    void inventoryAccountsFollowTheStock() {
        shop("close-stock");
        menu("close-stock");
        String menu = priceBook("close-stock");   // every price is confirmed, so only the stock can mark a shift
        String one = shift("close-stock", "K1", AN);
        String two = shift("close-stock", "K3", AN);
        // W2 is empty: three bottles leave at no value, on account 156
        Map<String, Object> early = by(menu, sale("close-stock", two, 1, 30_000, 0, "WATER 3 10000 8 2222 0"));
        Document sold = sold("close-stock", early);
        assertEquals("0 156", TenantContext.call("close-stock", () -> store.get("PosSaleCost", (String) early.get("receipt_number"))).map(c -> plain(c.get("value")) + " " + c.getString("account")).orElseThrow());
        TenantContext.run("close-stock", () -> receive("W2", "WATER", 10, 4500));   // the three that were missing get their value now
        sold("close-stock", giveBack("close-stock", two, 2, sold, 10_000, 0, true));
        sold("close-stock", by(menu, water("close-stock", two, 3)));
        sold("close-stock", by(menu, water("close-stock", one, 1)));
        // An item that is unknown to the stock ledger by now: sold, and nothing taken
        TenantContext.run("close-stock", () -> store.insert("Item", Map.of("code", "TEA", "title", "TEA", "group", "G", "stock_unit", "PC", "stocked", false,
                "sellable", true, "sale_price", 20_000, "tax_category", "NONE"), "fixture"));
        sold("close-stock", by(priceBook("close-stock"), sale("close-stock", two, 4, 20_000, 0, "TEA 1 20000 - 0 0")));
        close("close-stock", one, OPENING + 10_000);
        close("close-stock", two, OPENING + 30_000 - 10_000 + 10_000 + 20_000);
        figures(shiftNow("close-stock", one), "stock_open 0", "without_recipe 0", "prices_to_check 0", "times_to_check 0", "drafts 0", "needs_review false");
        figures(shiftNow("close-stock", two), "stock_open 0", "without_recipe 1", "prices_to_check 0", "times_to_check 0", "drafts 0", "needs_review false");
        assertBooksAgree("close-stock");
    }

    /** Water at 10,000 with VAT is on the menu, so that a book can confirm prices. */
    private void menu(String tenant) {
        TenantContext.run(tenant, () -> {
            store.insert("Company", Map.of("legal_name", "Cafe", "tax_code", "0100000000", "address", "x", "tax_method", "Deduction"), "fixture");
            store.insert("TaxCategory", Map.of("code", "VAT8", "receipt_label", "VAT 8%", "rate_percent", 8), "fixture");
            store.insert("TaxCategory", Map.of("code", "NONE", "receipt_label", "No VAT", "treatment", "Exempt"), "fixture");
            store.update("Item", "WATER", Map.of("sellable", true, "sale_price", 10_000, "tax_category", "VAT8")).orElseThrow();
        });
    }

    /** Something made to order for 20,000 without VAT. */
    private void drink(String code) {
        store.insert("Item", Map.of("code", code, "title", code, "group", "G", "stock_unit", "PC", "stocked", false, "sellable", true, "sale_price", 20_000, "tax_category", "NONE"), "fixture");
    }

    private void recipe(String item, String size, String ingredient, String unit) {
        store.submit("Recipe", store.insert("Recipe", Map.of("item", item, "size", size, "ingredients", List.of(Map.of("item", ingredient, "quantity", 1, "unit", unit))), "fixture").name()).orElseThrow();
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-norecipe/store-manager")
    void aShopWithoutRecipesIsNotToldToReviewEveryShift() {
        shop("close-norecipe");
        menu("close-norecipe");
        TenantContext.run("close-norecipe", () -> List.of("TEA", "COFFEE").forEach(this::drink));
        String book = priceBook("close-norecipe");
        String shift = shift("close-norecipe", "K1", AN);
        Document tea = sold("close-norecipe", by(book, sale("close-norecipe", shift, 1, 20_000, 0, "TEA 1 20000 - 0 0")));
        sold("close-norecipe", by(book, sale("close-norecipe", shift, 2, 50_000, 0, "TEA 1 20000 - 0 0", "COFFEE 1 20000 - 0 0", "WATER 1 10000 8 741 0")));
        sold("close-norecipe", by(book, water("close-norecipe", shift, 3)));
        sold("close-norecipe", giveBack("close-norecipe", shift, 4, tea, 20_000, 0, true));
        close("close-norecipe", shift, OPENING + 60_000);
        figures(shiftNow("close-norecipe", shift), "without_recipe 3", "stock_open 0", "prices_to_check 0", "times_to_check 0", "drafts 0", "needs_review false");
        assertBooksAgree("close-norecipe");
    }

    /** One shift for each kind of goods that should have left the stock and did not; every price is confirmed. */
    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-gaps/store-manager")
    void goodsThatShouldHaveBeenTakenMarkTheShift() {
        String t = "close-gaps";
        shop(t);
        menu(t);
        TenantContext.run(t, () -> {
            List.of("TEA", "OLD", "UNIT", "SIZED", "TOPPED").forEach(this::drink);
            for (String ingredient : List.of("SYRUP", "CREAM", "JELLY")) {
                store.insert("Item", Map.of("code", ingredient, "title", ingredient, "group", "G", "stock_unit", "PC", "stocked", true), "fixture");
            }
            store.insert("UoM", Map.of("code", "BOX", "title", "Box"), "fixture");
            store.update("Item", "CREAM", Map.of("units", List.of(Map.of("unit", "BOX", "factor", 10)))).orElseThrow();
            recipe("OLD", "", "SYRUP", "PC");
            recipe("UNIT", "", "CREAM", "BOX");
            recipe("SIZED", "L", "WATER", "PC");
            recipe("TOPPED", "", "WATER", "PC");
            store.insert("ModifierGroup", Map.of("code", "TOP", "title", "Topping", "applies_to", List.of(Map.of("item", "TOPPED")), "options", List.of(Map.of("code", "J", "title", "Jelly")),
                    "effects", List.of(Map.of("option", "J", "item", "JELLY", "quantity", 1, "unit", "PC"))), "fixture");
            // Changed after they were used
            store.update("Item", "SYRUP", Map.of("stocked", false)).orElseThrow();
            store.update("Item", "CREAM", Map.of("units", List.of())).orElseThrow();
            store.update("Item", "JELLY", Map.of("stocked", false)).orElseThrow();
        });
        String book = priceBook(t);
        int number = 0;
        for (String kind : List.of("OLD NotStocked", "UNIT UnknownUnit", "SIZED NoRecipeForSize", "TOPPED NoRecipe", "WATER Refused")) {
            String item = kind.split(" ")[0];
            String shift = shift(t, "K1", AN);
            boolean refused = item.equals("WATER");
            if (refused) TenantContext.run(t, () -> store.update("Warehouse", "W1", Map.of("active", false)).orElseThrow());   // nothing leaves it any more
            // Goods without a recipe on the same receipt do not hide what is missing
            Map<String, Object> sale = by(book, refused ? sale(t, shift, ++number, 30_000, 0, "WATER 1 10000 8 741 0", "TEA 1 20000 - 0 0")
                    : sale(t, shift, ++number, 40_000, 0, item + " 1 20000 - 0 0", "TEA 1 20000 - 0 0"));
            if (item.equals("TOPPED")) sale.put("lines", List.of(withOption(line("TOPPED 1 20000 - 0 0"), "TOP:J"), line("TEA 1 20000 - 0 0")));
            sold(t, sale);
            List<String> reasons = TenantContext.call(t, () -> store.get("PosSaleCost", (String) sale.get("receipt_number"))).orElseThrow().rows("gaps").stream().map(g -> g.getString("reason")).toList();
            assertTrue(reasons.contains(kind.split(" ")[1]), kind + " in " + reasons);
            close(t, shift, OPENING + (refused ? 30_000 : 40_000));
            figures(shiftNow(t, shift), "stock_open 1", "without_recipe 0", "prices_to_check 0", "times_to_check 0", "drafts 0", "needs_review true");
        }
    }

    private static Map<String, Object> withOption(Map<String, Object> line, String options) {
        line.put("options", options);
        return line;
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-account/store-manager")
    void aChangedInventoryAccountIsCreditedWithWhatWasSoldFromIt() {
        shop("close-account");
        TenantContext.run("close-account", () -> receive("W2", "WATER", 2, 4000));
        String shift = shift("close-account", "K3", AN);
        sold("close-account", sale("close-account", shift, 1, 20_000, 0, "WATER 2 10000 8 1481 0"));   // now W2 is empty and may change its account
        // 156 still shows the 8,000 that the open shift will take from it
        TenantContext.run("close-account", () -> {
            store.update("InventoryAccounts", "inventory-accounts", Map.of("warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", "157")))).orElseThrow();
            receive("W2", "BREAD", 1, 9000);
        });
        sold("close-account", sale("close-account", shift, 2, 21_000, 0, "BREAD 1 21000 5 1000 0"));
        close("close-account", shift, OPENING + 41_000);
        assertEquals(List.of("1111 debit 41000", "156 credit 8000", "157 credit 9000", "33311 credit 2481", "5111 credit 38519", "632 debit 17000"), voucher("close-account", shift));
        assertEquals("0", balance("close-account", "156"));
        assertEquals("0", balance("close-account", "157"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-dates/store-manager")
    void aShiftIsPostedOnItsOwnDayAndALateSaleToday() {
        shop("close-dates");
        String shift = shift("close-dates", "K1", AN);
        LocalDate today = TenantContext.call("close-dates", () -> clock.today());
        String yesterday = today.minusDays(1).toString();
        Document opened = shiftNow("close-dates", shift);
        TenantContext.run("close-dates", () -> store.updateSystemFields("PosShift", shift, opened.version(), Map.of("business_date", yesterday)).orElseThrow());
        Document sale = sold("close-dates", water("close-dates", shift, 1));
        close("close-dates", shift, OPENING + 10_000);
        Document late = sold("close-dates", late(water("close-dates", shift, 2)));
        assertEquals(yesterday, late.getString("business_date"));   // the day the customer paid
        assertEquals(Set.of(yesterday), datesOf("close-dates", shift));
        assertEquals(Set.of(today.toString()), datesOf("close-dates", late.name()));
        TenantContext.run("close-dates", () -> {
            assertEquals(yesterday, stock.entries(sale.name(), null, null, 9).getFirst().get("posting_date").toString());
            assertEquals(today.toString(), stock.entries(late.name(), null, null, 9).getFirst().get("posting_date").toString());
        });
    }

    // --- The count ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-count/cashier")
    void aCashierCountsWithoutBeingToldWhatIsMissing() {
        shop("close-count");
        String shift = shift("close-count", "K1", AN);
        sold("close-count", water("close-count", shift, 1));
        submit("close-count", shift).then().statusCode(422).body("details.code", contains("pos.shift.not-counted"));
        count("close-count", shift, -1).statusCode(422).body("details.code", contains("pos.shift.count-negative"));
        count("close-count", shift, 504_999).statusCode(200).body("data.expected_cash", nullValue()).body("data.cash_difference", nullValue());   // 5,001 are missing
        String answer = submit("close-count", shift).then().statusCode(422).body("details.code", contains("pos.shift.difference-too-large")).extract().asString();
        for (String amount : List.of("510000", "510,000", "510.000", "5001", "5,001", "5.001", "5000", "5,000", "5.000")) assertFalse(answer.contains(amount), answer);
        assertEquals(0, shiftNow("close-count", shift).docstatus());
        count("close-count", shift, 505_000).statusCode(200).body("data.first_count", equalTo(504_999));   // exactly the limit
        submit("close-count", shift).then().statusCode(200);
        figures(shiftNow("close-count", shift), "first_count 504999", "counted_cash 505000", "cash_difference -5000");

        String surplus = shift("close-count", "K1", AN);
        count("close-count", surplus, OPENING + 5_001).statusCode(200);
        submit("close-count", surplus).then().statusCode(422).body("details.code", contains("pos.shift.difference-too-large"));
        String strict = shift("close-count", "K3", AN);   // store S2 has a limit of its own
        count("close-count", strict, OPENING + 1_001).statusCode(200);
        submit("close-count", strict).then().statusCode(422).body("details.code", contains("pos.shift.difference-too-large"));
        close("close-count", strict, OPENING + 1_000);
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-recount/cashier")
    void aCashierCorrectsTheCountOnce() throws Exception {
        shop("close-recount");
        String shift = shift("close-recount", "K1", AN);
        count("close-recount", shift, 400_000).statusCode(200).body("data.counts", equalTo(1));
        count("close-recount", shift, 400_000).statusCode(200).body("data.counts", equalTo(1));   // sent again
        count("close-recount", shift, 410_000).statusCode(200).body("data.counts", equalTo(2));
        for (long third : new long[] {420_000, 400_000}) {
            count("close-recount", shift, third).statusCode(422).body("details.code", contains("pos.shift.counted-too-often"));
        }
        in("close-recount").body("{\"counted_cash\":null}").put("/api/doc/PosShift/" + shift);   // emptying it does not begin anew
        count("close-recount", shift, 420_000).statusCode(422).body("details.code", contains("pos.shift.counted-too-often"));
        in("close-recount").body("{\"counts\":0}").put("/api/doc/PosShift/" + shift).then().statusCode(422);
        TenantContext.run("close-recount", () -> store.update("PosShift", shift, Map.of("counted_cash", OPENING)).orElseThrow());   // nobody limits a manager
        figures(shiftNow("close-recount", shift), "counts 3", "first_count 400000", "counted_cash 500000");
        submit("close-recount", shift).then().statusCode(200).body("data.counts", equalTo(3));

        for (int round = 0; round < 5; round++) {   // one count is left, and several are sent at one moment
            String next = shift("close-recount", "K1", AN);
            count("close-recount", next, 1).statusCode(200);
            List<Callable<Integer>> work = IntStream.range(2, 6).<Callable<Integer>>mapToObj(i -> () -> count("close-recount", next, i).extract().statusCode()).toList();
            List<Integer> answers = atOnce(work);
            assertEquals(1, Collections.frequency(answers, 200), answers.toString());
            figures(shiftNow("close-recount", next), "counts 2");
            TenantContext.run("close-recount", () -> store.submit("PosShift", next).orElseThrow());
        }
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-follow/cashier")
    void aCountHoldsUntilTheNextReceipt() {
        shop("close-follow");
        String shift = shift("close-follow", "K1", AN);
        // 15,000 too much, and the limit is 5,000: selling for 10,000 without counting again would bring it down to that
        count("close-follow", shift, OPENING + 15_000).statusCode(200).body("data.counted_receipts", equalTo(0));
        submit("close-follow", shift).then().statusCode(422).body("details.code", contains("pos.shift.difference-too-large"));
        Document sold = sold("close-follow", water("close-follow", shift, 1));
        submit("close-follow", shift).then().statusCode(422).body("details.code", contains("pos.shift.receipts-after-count"));
        count("close-follow", shift, OPENING + 15_000).statusCode(200).body("data.counts", equalTo(2)).body("data.counted_receipts", equalTo(1));
        sold("close-follow", water("close-follow", shift, 2));
        submit("close-follow", shift).then().statusCode(422).body("details.code", contains("pos.shift.receipts-after-count"));
        for (long amount : new long[] {OPENING + 15_000, OPENING + 20_000}) {
            count("close-follow", shift, amount).statusCode(422).body("details.code", contains("pos.shift.counted-too-often"));
        }
        TenantContext.run("close-follow", () -> {   // from here on a manager
            assertEquals("pos.shift.receipts-after-count", closing(shift));
            store.update("PosShift", shift, Map.of("opening_cash", OPENING + 1_000)).orElseThrow();   // corrected, not counted
            assertEquals("pos.shift.receipts-after-count", closing(shift));
            store.update("PosShift", shift, Map.of("counted_cash", OPENING + 21_000)).orElseThrow();
            Map<String, Object> back = giveBack("close-follow", shift, 3, sold, 10_000, 0, true);
            store.submit("PosSale", store.insert("PosSale", back, AN).name()).orElseThrow();
            assertEquals("pos.shift.receipts-after-count", closing(shift));   // a return follows a count as well
            store.update("PosShift", shift, Map.of("counted_cash", OPENING + 11_000)).orElseThrow();
            store.submit("PosShift", shift).orElseThrow();
        });
        figures(shiftNow("close-follow", shift), "counts 4", "counted_receipts 3", "cash_difference 0");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-same/cashier")
    void theSameAmountIsCountedAgainAfterACardSale() {
        shop("close-same");
        String shift = shift("close-same", "K1", AN);
        for (int i = 0; i < 3; i++) count("close-same", shift, OPENING).statusCode(200).body("data.counts", equalTo(1));
        sold("close-same", sale("close-same", shift, 1, 0, 10_000, "WATER 1 10000 8 741 0"));
        submit("close-same", shift).then().statusCode(422).body("details.code", contains("pos.shift.receipts-after-count"));
        for (int i = 0; i < 3; i++) count("close-same", shift, OPENING).statusCode(200).body("data.counts", equalTo(2)).body("data.counted_receipts", equalTo(1));
        submit("close-same", shift).then().statusCode(200);
        figures(shiftNow("close-same", shift), "cash_difference 0", "counts 2");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-during/cashier")
    void aSaleSavedDuringACountMakesItVoid() throws Exception {
        shop("close-during");
        String shift = shift("close-during", "K1", AN);
        CountDownLatch selling = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        Map<String, Object> sale = water("close-during", shift, 1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> sold = pool.submit(() -> TenantContext.run("close-during", () -> tx.inTenantTx(conn -> {
                store.submit("PosSale", store.insert("PosSale", sale, AN).name()).orElseThrow();
                selling.countDown();
                assertTrue(commit.await(30, TimeUnit.SECONDS));
                return null;
            })));
            try {
                assertTrue(selling.await(30, TimeUnit.SECONDS));
                Future<Integer> counted = pool.submit(() -> count("close-during", shift, OPENING).extract().statusCode());
                assertThrows(TimeoutException.class, () -> counted.get(1, TimeUnit.SECONDS));   // it has not seen the sale and waits for it
                commit.countDown();
                sold.get(30, TimeUnit.SECONDS);
                assertEquals(200, counted.get(30, TimeUnit.SECONDS));
            } finally {
                commit.countDown();
            }
        }
        figures(shiftNow("close-during", shift), "counted_receipts 0");
        submit("close-during", shift).then().statusCode(422).body("details.code", contains("pos.shift.receipts-after-count"));
        close("close-during", shift, OPENING + 10_000);
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/close-manager/store-manager")
    void aManagerClosesWithAnyDifference() {
        shop("close-manager");
        String shift = shift("close-manager", "K1", AN);
        for (long other : new long[] {1, 2, 3}) count("close-manager", shift, other).statusCode(200);
        close("close-manager", shift, OPENING - 90_000);
        figures(shiftNow("close-manager", shift), "counts 4", "first_count 1");
        assertEquals(List.of("1111 credit 90000", "1381 debit 90000"), voucher("close-manager", shift));
        assertEquals("u-manager", shiftNow("close-manager", shift).getString("closed_by"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-cashier/cashier")
    void aCashierWritesNothingButTheCountOfTheirOwnShift() {
        shop("close-cashier");
        String own = shift("close-cashier", "K1", AN);
        String theirs = shift("close-cashier", "K2", BINH);
        String url = "/api/doc/PosShift/";
        in("close-cashier").body("{\"opening_cash\":1}").put(url + own).then().statusCode(403);
        in("close-cashier").body("{\"counted_cash\":500000,\"opening_cash\":1}").put(url + own).then().statusCode(403);
        for (String field : List.of("expected_cash", "first_count", "business_date", "late_sales", "counted_by", "first_counted_by")) {
            in("close-cashier").body("{\"" + field + "\":" + (field.equals("business_date") ? "\"2020-01-01\"" : "1") + "}").put(url + own).then().statusCode(422);
        }
        Response count = in("close-cashier").body("{\"counted_cash\":500000}").put(url + theirs);
        assertTrue(Set.of(403, 404).contains(count.statusCode()), count.asString());
        Response close = submit("close-cashier", theirs);
        assertTrue(Set.of(403, 404).contains(close.statusCode()), close.asString());
        figures(shiftNow("close-cashier", theirs), "counted_cash null");
        TenantContext.run("close-cashier", () -> store.update("PosShift", theirs, Map.of("counted_cash", OPENING)));
        assertTrue(Set.of(403, 404).contains(submit("close-cashier", theirs).statusCode()));
        assertEquals(0, shiftNow("close-cashier", theirs).docstatus());
        Map<String, Object> early = opening("K3");
        early.put("counted_cash", 1);
        in("close-cashier").body(text(early)).post("/api/doc/PosShift").then().statusCode(422).body("details.code", contains("pos.shift.count-too-early"));

        close("close-cashier", own, OPENING);
        count("close-cashier", own, 1).statusCode(422);
        in("close-cashier").get("/api/doc/PosAccounts").then().statusCode(403);
        in("close-cashier").get("/api/doc/PosAccounts/pos-accounts").then().statusCode(403);
        in("close-cashier").body("{}").post("/api/doc/PosAccounts").then().statusCode(403);
        Set<String> told = in("close-cashier").get(url + own).then().statusCode(200).extract().<Map<String, Object>>path("data").keySet();
        assertTrue(told.stream().noneMatch(f -> f.contains("cost") || f.contains("account") || f.contains("margin")), told.toString());
        mcp("close-cashier", "tools/list", "{}").body("result.tools.name", not(hasItem("submit_document")));
    }

    // --- Who else ---

    private static ValidatableResponse mcp(String tenant, String method, String params) {
        return in(tenant).header("Accept", "application/json, text/event-stream")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}").post("/mcp").then().statusCode(200);
    }

    @Test
    @TestSecurity(user = "u-books", roles = {"/tenants/close-books/accountant", "/tenants/close-other/accountant"})
    void anAccountantSetsTheAccountsAndClosesNothing() {
        shop("close-books");
        shop("close-other");
        String shift = shift("close-books", "K1", AN);
        TenantContext.run("close-books", () -> store.update("PosShift", shift, Map.of("counted_cash", OPENING)));
        count("close-books", shift, 1).statusCode(403);
        submit("close-books", shift).then().statusCode(403);
        in("close-books").body("{\"difference_limit\":7000}").put("/api/doc/PosAccounts/pos-accounts").then().statusCode(200);
        in("close-other").get("/api/doc/PosAccounts/pos-accounts").then().statusCode(200).body("data.difference_limit", equalTo(5000));
        in("close-other").get("/api/doc/PosShift/" + shift).then().statusCode(404);
        submit("close-other", shift).then().statusCode(404);
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/close-roles/store-manager")
    void aManagerDoesNotSeeTheAccounts() {
        shop("close-roles");
        in("close-roles").get("/api/doc/PosAccounts/pos-accounts").then().statusCode(403);
        in("close-roles").body("{\"difference_limit\":1}").put("/api/doc/PosAccounts/pos-accounts").then().statusCode(403);
    }

    @Test
    @TestSecurity(user = "u-bot", roles = "/tenants/close-bot/release-bot")
    void theReleaseBotNeitherCountsNorCloses() {
        shop("close-bot");
        String shift = shift("close-bot", "K1", AN);
        TenantContext.run("close-bot", () -> store.update("PosShift", shift, Map.of("counted_cash", OPENING)));
        count("close-bot", shift, 1).statusCode(403);
        submit("close-bot", shift).then().statusCode(403);
        in("close-bot").get("/api/doc/PosAccounts").then().statusCode(403);
        mcp("close-bot", "tools/call", "{\"name\":\"create_document\",\"arguments\":{\"doctype\":\"PosAccounts\",\"data\":{}}}").body("result.isError", equalTo(true));
        mcp("close-bot", "tools/list", "{}").body("result.tools.name.findAll { it.contains('submit') || it.contains('update') }", equalTo(List.of()));
    }

    // --- The accounts ---

    private List<String> wrong(Map<String, Object> change) {
        return assertThrows(DocValidationException.class, () -> store.update("PosAccounts", "pos-accounts", change)).messages().stream()
                .map(m -> m.code() + " " + m.params().get("field")).toList();
    }

    @Test
    void theAccountsOfSalesFitAndNeverHoldStock() {
        TenantContext.run("close-bare", () -> {   // nothing to hold on to while the rule is checked
            for (String a : List.of("1111 Asset", "1121 Asset", "5111 Income", "33311 Liability", "1381 Asset", "3381 Liability")) {
                store.insert("Account", Map.of("account_number", a.split(" ")[0], "account_name", a, "root_type", a.split(" ")[1]), "fixture");
            }
            Map<String, Object> accounts = posAccounts();
            accounts.remove("stores");
            assertEquals("pos.shift.accounts-missing", assertThrows(DocValidationException.class, () -> store.insert("PosAccounts", accounts, "fixture")).messages().getFirst().code());
        });
        shop("close-setup");
        TenantContext.run("close-setup", () -> {
            assertEquals(List.of("pos.accounts.type-wrong revenue"), wrong(Map.of("revenue", "33311")));
            assertEquals(List.of("pos.accounts.type-wrong cash"), wrong(Map.of("cash", "3381")));
            assertEquals(List.of("pos.accounts.holds-stock bank"), wrong(Map.of("bank", "156")));
            assertEquals(List.of("pos.accounts.holds-stock cash_shortage"), wrong(Map.of("cash_shortage", "152")));
            assertEquals(List.of("pos.accounts.shortage-is-money cash_shortage"), wrong(Map.of("cash_shortage", "1111")));
            assertEquals(List.of("pos.accounts.limit-negative difference_limit"), wrong(Map.of("difference_limit", -1)));
            assertEquals(List.of("pos.accounts.store-repeated stores[1].store"), wrong(Map.of("stores", List.of(Map.of("store", "S1", "difference_limit", 1), Map.of("store", "S1", "difference_limit", 2)))));
            assertEquals("doc.already-exists", assertThrows(DocValidationException.class, () -> store.insert("PosAccounts", posAccounts(), "fixture")).messages().getFirst().code());
            // From the other side: 1121 has never been posted to, and would otherwise be free to hold stock
            usedBySales(Map.of("warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", "1121"))));
            store.update("InventoryAccounts", "inventory-accounts", Map.of("warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", "157")))).orElseThrow();
        });
    }

    private void usedBySales(Map<String, Object> change) {
        assertEquals(List.of("pos.accounts.used-by-sales"), assertThrows(DocValidationException.class,
                () -> store.update("InventoryAccounts", "inventory-accounts", change)).messages().stream().map(m -> m.code()).toList());
    }

    @Test
    void oneAccountGivenToBothSidesAtOnceGoesToOne() throws Exception {
        shop("close-both");
        for (int round = 0; round < 10; round++) {
            List<Boolean> done = atOnce(List.of(
                    () -> saved("close-both", "PosAccounts", "pos-accounts", Map.of("bank", "157")),
                    () -> saved("close-both", "InventoryAccounts", "inventory-accounts", Map.of("warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", "157"))))));
            assertEquals(1, Collections.frequency(done, true), done.toString());
            saved("close-both", "PosAccounts", "pos-accounts", Map.of("bank", "1121"));
            saved("close-both", "InventoryAccounts", "inventory-accounts", Map.of("warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", "156"))));
        }
    }

    private boolean saved(String tenant, String doctype, String name, Map<String, Object> change) {
        return TenantContext.call(tenant, () -> {
            try {
                return store.update(doctype, name, change).isPresent();
            } catch (DocValidationException refused) {
                assertTrue(refused.messages().stream().allMatch(m -> m.code().startsWith("pos.accounts.")), refused.getMessage());
                return false;
            }
        });
    }

    @Test
    void aShiftNeedsBothSetsOfAccountsWhenItOpens() {
        TenantContext.run("close-missing", () -> {
            store.insert("Warehouse", Map.of("code", "W1", "title", "x"), "fixture");
            store.insert("Store", Map.of("code", "S1", "title", "x", "address", "x"), "fixture");
            for (String a : List.of("152 Asset", "632 Expense", "331 Liability", "642 Expense", "1381 Asset", "3381 Liability", "1111 Asset", "1121 Asset", "5111 Income",
                    "33311 Liability")) {
                store.insert("Account", Map.of("account_number", a.split(" ")[0], "account_name", a, "root_type", a.split(" ")[1]), "fixture");
            }
            store.insert("InventoryAccounts", Map.of("inventory_account", "152", "cost_of_goods_sold", "632", "receipt_counterpart", "331", "issue_expense", "642",
                    "count_shortage", "1381", "count_surplus", "3381"), "fixture");
            register("K1", "S1", "W1");
            assertEquals(List.of("pos.shift.pos-accounts-missing"), assertThrows(DocValidationException.class,
                    () -> store.insert("PosShift", opening("K1"), AN)).messages().stream().map(m -> m.code()).toList());
            Map<String, Object> accounts = posAccounts();
            accounts.remove("stores");
            store.insert("PosAccounts", accounts, "fixture");
            store.insert("PosShift", opening("K1"), AN);
            usedBySales(Map.of("inventory_account", "1121"));
        });
    }

    // --- Late sales ---

    private static final List<String> VOUCHER_OF_WATER = List.of("1111 debit 10000", "152 credit 4000", "33311 credit 741", "5111 credit 9259", "632 debit 4000");

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-late/store-manager")
    void aLateSaleIsBookedOnItsOwnAndCanBeReturned() {
        shop("close-late");
        String shift = shift("close-late", "K1", AN);
        Document early = sold("close-late", late(water("close-late", shift, 1)));   // the shift is open, so it is not late
        assertEquals("false", String.valueOf(early.get("late")));
        assertEquals(List.of(), voucher("close-late", early.name()));
        close("close-late", shift, OPENING + 20_000);   // the cash of the sale to come is in the drawer
        assertEquals(List.of("1111 debit 20000", "152 credit 4000", "33311 credit 741", "3381 credit 10000", "5111 credit 9259", "632 debit 4000"), voucher("close-late", shift));

        Map<String, Object> sale = water("close-late", shift, 2);
        refused("close-late", sale, "pos.shift.closed");
        Map<String, Object> late = late(sale);
        Document sold = sold("close-late", late);
        assertEquals(sale.get("receipt_number") + "-L", sold.getString("receipt_number"));
        assertEquals("true", String.valueOf(sold.get("late")));
        for (int i = 0; i < 2; i++) send("close-late", late).then().statusCode(200).header("Idempotent-Replay", equalTo("true"));
        assertEquals(VOUCHER_OF_WATER, voucher("close-late", sold.name()));
        sold("close-late", late(sale("close-late", shift, 3, 0, 10_000, "WATER 1 10000 8 741 0")));
        figures(shiftNow("close-late", shift), "late_sales 2", "late_total 20000", "late_cash 10000", "needs_review true", "sales_count 1", "sales_total 10000", "cash_difference 10000");
        assertBooksAgree("close-late");

        String next = shift("close-late", "K1", AN);
        figures(shiftNow("close-late", next), "first_counter 4");   // late receipts were printed as well
        refused("close-late", late(giveBack("close-late", shift, 4, sold, 10_000, 0, true)), "pos.shift.closed");
        Document back = sold("close-late", late(giveBack("close-late", next, 4, sold, 10_000, 0, true)));
        assertEquals("false", String.valueOf(back.get("late")));
        close("close-late", next, OPENING - 10_000);
        assertEquals(List.of("1111 credit 10000", "152 debit 4000", "33311 debit 741", "5111 debit 9259", "632 credit 4000"), voucher("close-late", next));
        assertBooksAgree("close-late");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-numbers/cashier")
    void aLateSaleNeverTakesANumberOfTheNextShift() throws Exception {
        shop("close-numbers");
        String first = shift("close-numbers", "K1", AN);
        close("close-numbers", first, OPENING);
        String second = shift("close-numbers", "K1", AN);   // begins with 1 as well: nobody knows of the receipts that did not arrive
        String number = (String) water("close-numbers", second, 1).get("receipt_number");
        assertEquals(number, sold("close-numbers", water("close-numbers", second, 1)).getString("receipt_number"));
        assertEquals(number + "-L", sold("close-numbers", late(water("close-numbers", first, 1))).getString("receipt_number"));   // after the next shift used it
        assertEquals(number + "-L2", sold("close-numbers", late(water("close-numbers", first, 1))).getString("receipt_number"));
        String other = (String) water("close-numbers", first, 2).get("receipt_number");
        assertEquals(other + "-L", sold("close-numbers", late(water("close-numbers", first, 2))).getString("receipt_number"));   // before it does
        assertEquals(other, sold("close-numbers", water("close-numbers", second, 2)).getString("receipt_number"));
        close("close-numbers", second, OPENING + 20_000);

        // One number, two closed shifts, all at once
        List<Callable<Integer>> work = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Map<String, Object> sale = late(water("close-numbers", i % 2 == 0 ? first : second, 3));
            work.add(() -> send("close-numbers", sale).statusCode());
        }
        assertEquals(Collections.nCopies(6, 201), atOnce(work));
        figures(shiftNow("close-numbers", first), "late_sales 6");
        figures(shiftNow("close-numbers", second), "late_sales 3");
        String third = (String) water("close-numbers", first, 3).get("receipt_number");
        Set<String> names = new HashSet<>();
        TenantContext.run("close-numbers", () -> store.find("PosSaleCost", Map.of(), 100).forEach(c -> names.add(c.name())));
        assertTrue(names.containsAll(List.of(third + "-L", third + "-L2", third + "-L3", third + "-L4", third + "-L5", third + "-L6")), names.toString());
        assertBooksAgree("close-numbers");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-draft/cashier")
    void aDraftOfAClosedShiftStaysOneAndTheSaleIsSentAnewAsLate() {
        shop("close-draft");
        String shift = shift("close-draft", "K1", AN);
        Map<String, Object> sale = water("close-draft", shift, 1);
        in("close-draft").body(text(sale)).post("/api/doc/PosSale").then().statusCode(201);
        close("close-draft", shift, OPENING);
        figures(shiftNow("close-draft", shift), "drafts 1", "needs_review true");
        in("close-draft").post("/api/doc/PosSale/" + sale.get("receipt_id") + "/submit").then().statusCode(422).body("details.code", contains("pos.shift.closed"));
        assertEquals(List.of(), voucher("close-draft", (String) sale.get("receipt_id")));
        Map<String, Object> anew = late(sale);
        anew.put("receipt_id", water("close-draft", shift, 1).get("receipt_id"));
        Document sold = sold("close-draft", anew);
        assertEquals(sale.get("receipt_number") + "-L", sold.getString("receipt_number"));
        assertEquals(VOUCHER_OF_WATER, voucher("close-draft", sold.name()));
        assertEquals(0, TenantContext.call("close-draft", () -> store.get("PosSale", (String) sale.get("receipt_id"))).orElseThrow().docstatus());
        assertBooksAgree("close-draft");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-printed/store-manager")
    void theNumberOnThePaperFindsEveryReceiptThatHasIt() {
        shop("close-printed");
        String first = shift("close-printed", "K1", AN);
        close("close-printed", first, OPENING);
        String second = shift("close-printed", "K1", AN);
        Map<String, Object> next = water("close-printed", second, 1);
        Map<String, Object> late = late(water("close-printed", first, 1));
        String printed = (String) next.get("receipt_number");
        assertEquals(printed, late.get("receipt_number"));
        sold("close-printed", next);
        Document sold = sold("close-printed", late);
        assertEquals(printed + "-L", sold.getString("receipt_number"));
        in("close-printed").queryParam("printed_number", printed).get("/api/doc/PosSale").then().statusCode(200)
                .body("name", containsInAnyOrder(next.get("receipt_id"), late.get("receipt_id")));
        Document back = sold("close-printed", giveBack("close-printed", second, 2, sold, 10_000, 0, true));
        assertEquals(back.getString("receipt_number"), back.getString("printed_number"));
        Map<String, Object> claimed = water("close-printed", second, 3);
        claimed.put("printed_number", "K1-1");
        send("close-printed", claimed).then().statusCode(422).body("details.code", contains("doctype.field.read-only"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-after/cashier")
    void aSaleMadeAfterClosingIsMarkedAndCountedApart() {
        shop("close-after");
        String shift = shift("close-after", "K1", AN);
        close("close-after", shift, OPENING);
        OffsetDateTime closed = OffsetDateTime.parse(shiftNow("close-after", shift).getString("closed_at"));
        // Seconds after closing, seconds that the device's clock was ahead and that are already taken off, and whether the sale is marked
        long[][] cases = {{-60, 0, 0}, {600, 0, 0}, {601, 0, 1}, {600, 3600, 0}, {601, 3600, 1}, {600, -3600, 0}, {601, -3600, 1}};
        int number = 0;
        for (long[] c : cases) {
            Map<String, Object> sale = late(water("close-after", shift, ++number));
            sale.put("device_time", closed.plusSeconds(c[0]).toString());
            if (c[1] != 0) sale.put("clock_offset", c[1]);
            send("close-after", sale).then().statusCode(201).body("data.late", equalTo(true)).body("data.after_closing", equalTo(c[2] == 1));
        }
        figures(shiftNow("close-after", shift), "late_sales 4", "late_total 40000", "late_cash 40000", "after_sales 3", "after_total 30000", "after_cash 30000", "needs_review true");
        assertBooksAgree("close-after");
        String open = shift("close-after", "K1", AN);
        send("close-after", late(water("close-after", open, 50))).then().statusCode(201).body("data.after_closing", equalTo(false));
    }

    // --- At once ---

    private static <T> List<T> atOnce(List<Callable<T>> work) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(work.size())) {
            List<Future<T>> answers = work.stream().map(w -> pool.submit(() -> {
                start.await();
                return w.call();
            })).toList();
            start.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : answers) out.add(f.get(90, TimeUnit.SECONDS));
            return out;
        }
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-race/store-manager")
    void ofSalesRacingAClosingEachIsInTheVoucherOrLate() throws Exception {
        shop("close-race");
        String shift = shift("close-race", "K1", AN);
        List<Map<String, Object>> sales = IntStream.rangeClosed(1, 100).mapToObj(i -> water("close-race", shift, i)).toList();
        CountDownLatch some = new CountDownLatch(20);
        List<Map<String, Object>> refused = Collections.synchronizedList(new ArrayList<>());
        // Two senders that pause between sales: with a receipt after every count, the shift could not be closed before the last one
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<?>> all = new ArrayList<>();
            for (Map<String, Object> sale : sales) {
                all.add(pool.submit(() -> {
                    Response r = send("close-race", sale);
                    if (r.statusCode() == 422) {
                        r.then().body("details.code", contains("pos.shift.closed"));
                        refused.add(sale);
                    } else {
                        assertEquals(201, r.statusCode(), r.asString());
                    }
                    some.countDown();
                    Thread.sleep(50);
                    return null;
                }));
            }
            assertTrue(some.await(60, TimeUnit.SECONDS));
            closeBetweenSales("close-race", shift, OPENING);
            for (Future<?> f : all) f.get(60, TimeUnit.SECONDS);
        }
        int accepted = 100 - refused.size();
        assertTrue(accepted >= 20 && accepted < 100, "closed after " + accepted);
        Document closed = shiftNow("close-race", shift);
        figures(closed, "sales_count " + accepted, "sales_total " + accepted * 10_000, "cash_difference " + -accepted * 10_000, "stock_open 0");
        // The shortage is all that was sold, for nobody counted it
        assertEquals(List.of("1381 debit " + accepted * 10_000, "152 credit " + accepted * 4_000, "33311 credit " + accepted * 741, "5111 credit " + accepted * 9_259, "632 debit " + accepted * 4_000),
                voucher("close-race", shift));
        assertBooksAgree("close-race");

        List<Callable<Integer>> again = refused.stream().<Callable<Integer>>map(s -> () -> send("close-race", late(s)).statusCode()).toList();
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            for (Future<Integer> f : pool.invokeAll(again)) assertEquals(201, f.get());
        }
        figures(shiftNow("close-race", shift), "sales_count " + accepted, "late_sales " + refused.size(), "late_total " + refused.size() * 10_000);
        assertEquals("-925900", balance("close-race", "5111"));   // 100 sales, each once
        assertEquals("-74100", balance("close-race", "33311"));
        assertEquals("400000", balance("close-race", "632"));
        assertEquals("900 3600000", TenantContext.call("close-race", () -> plain(stock.balance("WATER", "W1").qty()) + " " + plain(stock.balance("WATER", "W1").value())));
        assertBooksAgree("close-race");
    }

    /** Counts and closes while others sell, again and again until no receipt came in between. */
    private static int closeBetweenSales(String tenant, String shift, long cash) {
        for (int attempt = 0; attempt < 500; attempt++) {
            count(tenant, shift, cash).statusCode(200);
            Response r = submit(tenant, shift);
            if (r.statusCode() == 200) return 200;
            r.then().statusCode(422).body("details.code", contains("pos.shift.receipts-after-count"));
        }
        throw new AssertionError("the shift never closed");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-twice/store-manager")
    void aShiftClosedTwiceAtOnceIsPostedOnce() throws Exception {
        shop("close-twice");
        for (int round = 1; round <= 5; round++) {
            String shift = shift("close-twice", "K1", AN);
            sold("close-twice", water("close-twice", shift, round));
            count("close-twice", shift, OPENING + 10_000).statusCode(200);
            List<Integer> answers = atOnce(Collections.nCopies(4, () -> submit("close-twice", shift).statusCode()));
            assertEquals(1, Collections.frequency(answers, 200), answers.toString());
            assertEquals(3, Collections.frequency(answers, 422), answers.toString());
            assertEquals(VOUCHER_OF_WATER, voucher("close-twice", shift));
        }
        assertBooksAgree("close-twice");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-mix/store-manager")
    void closingsLateSalesStockDocumentsAndSettingsNeverDeadlock() throws Exception {
        shop("close-mix");
        String closed = null;
        for (int round = 0; round < 6; round++) {
            String one = shift("close-mix", "K1", AN);
            String two = shift("close-mix", "K2", AN);
            List<Callable<Integer>> work = new ArrayList<>();
            for (int i = 0; closed != null && i < 2; i++) {   // some that are late for certain
                Map<String, Object> sale = late(water("close-mix", closed, round * 10 + i + 5));
                work.add(() -> send("close-mix", sale).statusCode());
            }
            closed = one;
            for (String shift : List.of(one, two)) {
                for (int i = 0; i < 4; i++) {
                    Map<String, Object> sale = water("close-mix", shift, round * 10 + i + 1);
                    work.add(() -> {
                        Response r = send("close-mix", sale);
                        return r.statusCode() == 422 ? send("close-mix", late(sale)).statusCode() : r.statusCode();
                    });
                }
                work.add(() -> closeBetweenSales("close-mix", shift, OPENING) + 1);
            }
            for (int i = 0; i < 3; i++) {
                int cost = 3_000 + 500 * i;
                work.add(() -> TenantContext.call("close-mix", () -> { receive("W1", "WATER", 7, cost); return 201; }));
            }
            String account = round % 2 == 0 ? "157" : "156";
            work.add(() -> TenantContext.call("close-mix", () -> {
                store.update("InventoryAccounts", "inventory-accounts", Map.of("warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", account)))).orElseThrow();
                return 201;
            }));
            assertEquals(Collections.nCopies(work.size(), 201), atOnce(work));
        }
        assertEquals(plain(-58 * 9_259), balance("close-mix", "5111"));
        assertBooksAgree("close-mix");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-turn/store-manager")
    void aCountHasItsTurnBeforeSalesThatCameLater() throws Exception {
        shop("close-turn");
        String shift = shift("close-turn", "K1", AN);
        Map<String, Object> first = water("close-turn", shift, 1);
        Map<String, Object> later = sale("close-turn", shift, 2, 21_000, 0, "BREAD 1 21000 5 1000 0");   // for one item they would wait for each other in the stock ledger
        CountDownLatch holds = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SaleGate.AT.put("close-turn", () -> {
            SaleGate.AT.remove("close-turn");   // only the first sale stops
            holds.countDown();
            try {
                assertTrue(release.await(60, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
            try {
                Future<Integer> one = pool.submit(() -> send("close-turn", first).statusCode());
                assertTrue(holds.await(60, TimeUnit.SECONDS));
                Future<Integer> count = pool.submit(() -> count("close-turn", shift, OPENING + 10_000).extract().statusCode());
                awaitWaiting(1, count);
                Future<Integer> two = pool.submit(() -> send("close-turn", later).statusCode());
                awaitWaiting(2, two);   // behind the count, though the first sale would share the shift with it
                release.countDown();
                assertEquals(List.of(201, 200, 201), List.of(one.get(60, TimeUnit.SECONDS), count.get(60, TimeUnit.SECONDS), two.get(60, TimeUnit.SECONDS)));
            } finally {
                release.countDown();
            }
        }
        submit("close-turn", shift).then().statusCode(422).body("details.code", contains("pos.shift.receipts-after-count"));   // it had seen neither
        close("close-turn", shift, OPENING + 31_000);
        figures(shiftNow("close-turn", shift), "sales_count 2", "cash_difference 0");
        assertBooksAgree("close-turn");
    }

    /** Waits until so many transactions wait for another one, and fails when {@code last} gets its answer without waiting. */
    private void awaitWaiting(int expected, Future<Integer> last) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            int waiting = TenantContext.call("close-turn", () -> tx.inTenantTx(conn -> {
                try (var rs = conn.createStatement().executeQuery("SELECT count(*) FROM pg_stat_activity WHERE usename = current_user AND cardinality(pg_blocking_pids(pid)) > 0")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }));
            if (waiting >= expected) return;
            assertFalse(last.isDone(), "did not wait");
            assertTrue(System.nanoTime() < end, waiting + " wait");
            Thread.sleep(20);
        }
    }

    /** Holds for any change to the order of locks: with a late sale that takes the register before the shift, it fails. */
    @Test
    @TestSecurity(user = AN, roles = "/tenants/close-all/store-manager")
    void everythingThatHoldsAShiftAtOnceNeverDeadlocks() throws Exception {
        shop("close-all");
        String closed = shift("close-all", "K1", AN);
        sold("close-all", water("close-all", closed, 1));
        close("close-all", closed, OPENING + 10_000);
        long before = deadlocks("close-all");
        for (int round = 1; round <= 6; round++) {
            List<Callable<Integer>> work = new ArrayList<>();
            String old = closed;
            for (String shift : List.of(shift("close-all", "K1", AN), shift("close-all", "K2", AN))) {
                Document original = sold("close-all", water("close-all", shift, round * 100));
                for (int i = 1; i <= 3; i++) {
                    Map<String, Object> sale = water("close-all", shift, round * 100 + i);
                    work.add(() -> {
                        Response r = send("close-all", sale);
                        return answer(r, "pos.shift.closed") == 422 ? answer(send("close-all", late(sale)), "none") : 201;
                    });
                }
                for (int i = 4; i <= 5; i++) {   // two for one bottle: one of them comes too late in any case
                    Map<String, Object> back = giveBack("close-all", shift, round * 100 + i, original, 10_000, 0, true);
                    work.add(() -> {
                        answer(send("close-all", back), "pos.shift.closed", "pos.return.too-many-pieces");
                        return 201;
                    });
                }
                work.add(() -> closeBetweenSales("close-all", shift, OPENING) + 1);
                closed = shift;
            }
            for (int i = 6; i <= 7; i++) {
                Map<String, Object> sale = late(water("close-all", old, round * 100 + i));
                work.add(() -> answer(send("close-all", sale), "none"));
            }
            work.add(() -> {
                Response review = in("close-all").body("{\"shift\":\"" + old + "\",\"note\":\"seen\"}").post("/api/doc/PosShiftReview");
                if (answer(review, "pos.review.not-needed") == 201) {
                    answer(in("close-all").post("/api/doc/PosShiftReview/" + review.path("name") + "/submit"), "pos.review.sales-arrived");
                }
                return 201;
            });
            String account = round % 2 == 0 ? "157" : "156";
            work.add(() -> TenantContext.call("close-all", () -> {
                store.update("InventoryAccounts", "inventory-accounts", Map.of("warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", account)))).orElseThrow();
                return 201;
            }));
            assertEquals(Collections.nCopies(work.size(), 201), atOnce(work));
        }
        assertEquals(before, deadlocks("close-all"));
        assertBooksAgree("close-all");
    }

    /** The status, which must be a success or a refusal with one of {@code codes}. */
    private static int answer(Response r, String... codes) {
        if (r.statusCode() / 100 == 2) return r.statusCode();
        assertEquals(422, r.statusCode(), r.asString());
        List<String> refused = r.path("details.code");
        assertTrue(Arrays.asList(codes).containsAll(refused), r.asString());
        return 422;
    }

    private long deadlocks(String tenant) throws Exception {
        Thread.sleep(1_500);   // the database counts them a moment later
        return TenantContext.call(tenant, () -> tx.inTenantTx(conn -> {
            try (var rs = conn.createStatement().executeQuery("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()")) {
                rs.next();
                return rs.getLong(1);
            }
        }));
    }

    /** Copies a document of the tenant {@code copies} times, past every rule of the app. */
    private void copy(String doctype, String name, int copies) {
        tx.inTenantTx(conn -> {
            try (var ps = conn.prepareStatement("INSERT INTO astra_doc (tenant_id, doctype, name, docstatus, data, owner) "
                    + "SELECT tenant_id, doctype, name || '/' || n, docstatus, data, owner FROM astra_doc, generate_series(1, ?) n WHERE doctype = ? AND name = ?")) {
                ps.setInt(1, copies);
                ps.setString(2, doctype);
                ps.setString(3, name);
                assertEquals(copies, ps.executeUpdate());
            }
            return null;
        });
    }

    @Test
    void aTotalIsWholeOrThereIsNone() {
        shop("close-whole");
        String shift = shift("close-whole", "K1", AN);
        Map<String, Object> sale = water("close-whole", shift, 1);
        TenantContext.run("close-whole", () -> {
            store.submit("PosSale", store.insert("PosSale", sale, AN).name());
            store.update("PosShift", shift, Map.of("counted_cash", OPENING));
            copy("PosSale", (String) sale.get("receipt_id"), 1);   // submitted, and nothing says what it took from stock
            store.update("PosShift", shift, Map.of("counted_cash", OPENING));
            assertEquals("pos.shift.costs-differ", closing(shift));
            copy("PosSale", sale.get("receipt_id") + "/1", 19_998);
            copy("PosSaleCost", (String) sale.get("receipt_number"), 19_999);
            copy("PosSale", sale.get("receipt_id") + "/1/1", 1);   // the 20,001st
            assertEquals("pos.shift.too-many-receipts", closing(shift));
            assertEquals(0, store.get("PosShift", shift).orElseThrow().docstatus());
        });
        assertEquals(List.of(), voucher("close-whole", shift));
    }

    private String closing(String shift) { return assertThrows(DocValidationException.class, () -> store.submit("PosShift", shift)).messages().getFirst().code(); }

    @Test
    void aShiftOfTwoThousandReceiptsCloses() throws Exception {
        shop("close-large");
        String shift = shift("close-large", "K1", AN);
        TenantContext.run("close-large", () -> receive("W1", "WATER", 2000, 4000));
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Callable<Boolean>> work = IntStream.rangeClosed(1, 2000).<Callable<Boolean>>mapToObj(i -> () -> {
                Map<String, Object> sale = water("close-large", shift, i);
                return TenantContext.call("close-large", () -> store.submit("PosSale", store.insert("PosSale", sale, AN).name()).isPresent());
            }).toList();
            for (Future<Boolean> f : pool.invokeAll(work)) assertTrue(f.get());
        }
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long[] used = new long[2];
        TenantContext.run("close-large", () -> {
            store.update("PosShift", shift, Map.of("counted_cash", OPENING + 20_000_000));
            long bytes = threads.getThreadAllocatedBytes(Thread.currentThread().threadId());
            long start = System.nanoTime();
            store.submit("PosShift", shift).orElseThrow();
            used[0] = (System.nanoTime() - start) / 1_000_000;
            used[1] = (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - bytes) >> 20;
        });
        System.out.printf("Closing a shift of 2,000 receipts: %d ms, %d MB allocated%n", used[0], used[1]);
        assertEquals(List.of("1111 debit 20000000", "152 credit 8000000", "33311 credit 1482000", "5111 credit 18518000", "632 debit 8000000"), voucher("close-large", shift));
        assertBooksAgree("close-large");
        assertTrue(used[0] < 10_000, used[0] + " ms");
    }
}
