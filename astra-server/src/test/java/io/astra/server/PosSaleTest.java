package io.astra.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.astra.apps.pos.FakePriceBooks;
import io.astra.doctype.stock.StockLedgerStore;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.stock.StockLedger.Balance;
import io.astra.spi.stock.StockLedger.Movement;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shifts, sales and returns: what is refused, what is kept and flagged, and that stock and its cost always agree. */
@QuarkusTest
class PosSaleTest {

    private static final String AN = "u-an";
    private static final String BINH = "u-binh";
    private static final AtomicInteger COUNTER = new AtomicInteger();

    @Inject DocumentStore store;
    @Inject StockLedgerStore stock;
    @Inject TenantTransactions tx;
    @Inject BusinessClock clock;
    @Inject ObjectMapper json;

    // --- A café ---

    /**
     * MILK in litres, COFFEE and SUGAR in kilograms, WATER in bottles; a LATTE is made of the first three and TEA has no
     * recipe. K1 and K2 sell from W1, whose value is on account 152, and K3 from W2, on 156.
     */
    private void cafe(String tenant) {
        TenantContext.run(tenant, () -> {
            for (String unit : List.of("L", "ML", "KG", "G")) store.insert("UoM", Map.of("code", unit, "title", unit, "allow_fractions", true), "fixture");
            for (String unit : List.of("CUP", "BOTTLE")) store.insert("UoM", Map.of("code", unit, "title", unit), "fixture");
            store.insert("ItemGroup", Map.of("code", "G", "title", "Group"), "fixture");
            store.insert("TaxCategory", Map.of("code", "VAT8", "receipt_label", "VAT 8%", "rate_percent", 8), "fixture");
            item("MILK", "L", true, 0, "ML");
            item("COFFEE", "KG", true, 0, "G");
            item("SUGAR", "KG", true, 0, "G");
            item("WATER", "BOTTLE", true, 10_000, null);
            item("LATTE", "CUP", false, 45_000, null);
            item("TEA", "CUP", false, 20_000, null);
            recipe("", 200, 18, 10);
            recipe("L", 300, 27, 15);
            Map.of("152", "Asset", "156", "Asset", "1111", "Asset", "1381", "Asset", "3381", "Liability", "632", "Expense", "642", "Expense",
                    "511", "Income", "33311", "Liability")
                    .forEach((number, type) -> store.insert("Account", Map.of("account_number", number, "account_name", number, "root_type", type), "fixture"));
            for (String n : List.of("1", "2")) {
                store.insert("Warehouse", Map.of("code", "W" + n, "title", "Warehouse " + n), "fixture");
                store.insert("Store", Map.of("code", "S" + n, "title", "Store " + n, "address", "x"), "fixture");
            }
            store.insert("InventoryAccounts", Map.of("inventory_account", "152", "cost_of_goods_sold", "632", "receipt_counterpart", "1111", "issue_expense", "642",
                    "count_shortage", "1381", "count_surplus", "3381", "warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", "156"))), "fixture");
            store.insert("PosAccounts", Map.of("cash", "1111", "bank", "1111", "revenue", "511", "vat_payable", "33311", "cash_shortage", "1381",
                    "cash_surplus", "3381", "difference_limit", 0), "fixture");
            register("K1", "S1", "W1");
            register("K2", "S1", "W1");
            register("K3", "S2", "W2");
            for (String w : List.of("W1", "W2")) {
                stock.post("Test", "OPENING-" + w, clock.today(), List.of(received("MILK", w, "100", "L", "30000"), received("COFFEE", w, "10", "KG", "250000"),
                        received("SUGAR", w, "10", "KG", "20001"), received("WATER", w, "100", "BOTTLE", "4333.333333")));
            }
        });
    }

    private void item(String code, String unit, boolean stocked, int price, String thousandth) {
        Map<String, Object> data = new HashMap<>(Map.of("code", code, "title", code, "group", "G", "stock_unit", unit, "stocked", stocked));
        if (price > 0) data.putAll(Map.of("sellable", true, "sale_price", price, "tax_category", "VAT8"));
        if (thousandth != null) data.put("units", List.of(Map.of("unit", thousandth, "factor", 0.001)));
        store.insert("Item", data, "fixture");
    }

    private void recipe(String size, int milk, int coffee, int sugar) {
        String name = store.insert("Recipe", Map.of("item", "LATTE", "size", size, "ingredients", List.of(
                Map.of("item", "MILK", "quantity", milk, "unit", "ML"), Map.of("item", "COFFEE", "quantity", coffee, "unit", "G"),
                Map.of("item", "SUGAR", "quantity", sugar, "unit", "G"))), "fixture").name();
        store.submit("Recipe", name).orElseThrow();
    }

    private void register(String prefix, String shop, String warehouse) {
        store.insert("PosRegister", Map.of("receipt_prefix", prefix, "title", prefix, "store", shop, "warehouse", warehouse, "takes_vietqr", true,
                "device", "tablet-" + prefix), "fixture");
    }

    private static Movement received(String item, String warehouse, String qty, String unit, String rate) {
        return Movement.received(item, item, warehouse, new BigDecimal(qty), unit, new BigDecimal(rate));
    }

    private static Map<String, Object> opening(String register) {
        return Map.of("register", register, "device", "tablet-" + register, "opening_cash", 500_000);
    }

    /** Opens a shift in somebody's name, without a request. */
    private String shift(String tenant, String register, String cashier) {
        return TenantContext.call(tenant, () -> store.insert("PosShift", opening(register), cashier).name());
    }

    /** Counts nothing in the drawer and closes the shift, without a request, so whatever is missing is accepted. */
    private void close(String shift) {
        store.update("PosShift", shift, Map.of("counted_cash", 0)).orElseThrow();
        store.submit("PosShift", shift).orElseThrow();
    }

    // --- What a device sends ---

    /** {@code item quantity price-of-one [options]}, with 8 % VAT inside and no discount. */
    private static Map<String, Object> line(String text) {
        String[] p = text.split(" ");
        long net = Long.parseLong(p[1]) * Long.parseLong(p[2]);
        Map<String, Object> line = new LinkedHashMap<>(Map.of("item", p[0], "quantity", Integer.parseInt(p[1]), "unit_price", Long.parseLong(p[2]), "net", net,
                "tax_rate", 8, "tax", (net * 16 + 108) / 216));
        if (p.length > 3) line.put("options", p[3]);
        return line;
    }

    private static Map<String, Object> cash(long amount) { return new HashMap<>(Map.of("method", "Cash", "amount", amount)); }

    private Map<String, Object> receipt(String tenant, String shift) {
        Document s = TenantContext.call(tenant, () -> store.get("PosShift", shift)).orElseThrow();
        String day = LocalDate.parse(s.getString("business_date")).format(DateTimeFormatter.ofPattern("yyMMdd"));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("receipt_id", uuidV7());
        r.put("receipt_number", "%s-%s-%04d".formatted(s.getString("register"), day, COUNTER.incrementAndGet()));
        r.put("shift", shift);
        r.put("device_time", TenantContext.call(tenant, () -> clock.now()).toOffsetDateTime().toString());
        r.put("price_book", "fake-1");
        return r;
    }

    /** A sale paid in cash, to the last dong. */
    private Map<String, Object> sale(String tenant, String shift, String... lines) {
        Map<String, Object> r = receipt(tenant, shift);
        List<Map<String, Object>> rows = Arrays.stream(lines).map(PosSaleTest::line).toList();
        long total = rows.stream().mapToLong(l -> (Long) l.get("net")).sum();
        r.put("lines", new ArrayList<>(rows));
        r.put("total", total);
        r.put("payments", new ArrayList<>(List.of(cash(total))));
        return r;
    }

    private static String uuidV7() {
        UUID random = UUID.randomUUID();
        long high = System.currentTimeMillis() << 16 | 0x7000 | random.getMostSignificantBits() & 0xfff;
        return new UUID(high, random.getLeastSignificantBits()).toString();
    }

    /** Gives back {@code quantity} of the original's line {@code index}, for {@code refund} in cash. */
    private Map<String, Object> giveBack(String tenant, String shift, Document original, int index, int quantity, long refund, Boolean restock) {
        Map<String, Object> r = receipt(tenant, shift);
        Document.Row of = original.rows("lines").get(index);
        Map<String, Object> line = new HashMap<>(Map.of("item", of.getString("item"), "original_line", of.id(), "quantity", quantity));
        if (restock != null) line.put("restock", restock);
        r.putAll(Map.of("kind", "Return", "original", original.name(), "lines", new ArrayList<>(List.of(line)),
                "payments", refund == 0 ? List.of() : List.of(cash(refund))));
        return r;
    }

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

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
        send(tenant, sale).then().statusCode(201).body("docstatus", equalTo(1));
        return saved(tenant, sale);
    }

    private Document saved(String tenant, Map<String, Object> sale) {
        return TenantContext.call(tenant, () -> store.get("PosSale", (String) sale.get("receipt_id"))).orElseThrow();
    }

    private void refused(String tenant, Map<String, Object> sale, String... codesAndFields) {
        Response r = send(tenant, sale);
        assertEquals(422, r.statusCode(), r.asString());
        List<Map<String, Object>> details = r.path("details");
        assertEquals(List.of(codesAndFields), details.stream().map(d -> d.get("code") + (d.get("field") == null ? "" : " " + d.get("field"))).toList());
    }

    private static ValidatableResponse mcp(String tenant, String tool, String arguments) {
        return in(tenant).header("Accept", "application/json, text/event-stream")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}")
                .post("/mcp").then().statusCode(200);
    }

    // --- What is in stock and what was written about it ---

    private Document cost(String tenant, Map<String, Object> sale) {
        return TenantContext.call(tenant, () -> store.get("PosSaleCost", (String) sale.get("receipt_number"))).orElseThrow();
    }

    /** {@code item quantity value account} of every row. */
    private static List<String> rows(Document cost) {
        return cost.rows("rows").stream().map(r -> (r.getString("kind").equals("Movement") ? "" : "revaluation ") + r.getString("item") + " " + r.getString("quantity") + " "
                + plain(r.get("value")) + " " + r.getString("account")).toList();
    }

    private static List<String> gaps(Document cost) {
        return cost.rows("gaps").stream().map(g -> g.getString("item") + " " + g.getString("reason") + (g.get("quantity") == null ? "" : " " + g.getString("quantity") + " " + g.getString("unit"))).toList();
    }

    private static String plain(Object number) {
        BigDecimal n = new BigDecimal(number.toString()).stripTrailingZeros();
        return n.scale() < 0 ? n.setScale(0).toPlainString() : n.toPlainString();
    }

    private String inStock(String tenant, String item, String warehouse) {
        Balance b = TenantContext.call(tenant, () -> stock.balance(item, warehouse));
        return plain(b.qty()) + " " + plain(b.value());
    }

    /** All that PosSaleCost says a warehouse gained or lost is what the stock ledger says, item by item. */
    private void assertCostsEqualStock(String tenant, String warehouse, String account, Map<String, Balance> before) {
        TenantContext.run(tenant, () -> {
            Map<String, BigDecimal> qty = new TreeMap<>();
            Map<String, BigDecimal> value = new TreeMap<>();
            for (Document cost : store.find("PosSaleCost", Map.of(), 1000)) {
                for (Document.Row row : cost.rows("rows")) {
                    if (!warehouse.equals(row.getString("warehouse"))) continue;
                    assertEquals(account, row.getString("account"));
                    qty.merge(row.getString("item"), new BigDecimal(row.getString("quantity")), BigDecimal::add);
                    value.merge(row.getString("item"), new BigDecimal(row.getString("value")), BigDecimal::add);
                }
            }
            for (Balance b : stock.balances(warehouse)) {
                Balance was = before.get(b.item());
                assertEquals(plain(b.qty().subtract(was.qty())), plain(qty.getOrDefault(b.item(), BigDecimal.ZERO)), b.item());
                assertEquals(plain(b.value().subtract(was.value())), plain(value.getOrDefault(b.item(), BigDecimal.ZERO)), b.item());
            }
        });
    }

    private Map<String, Balance> balances(String tenant, String warehouse) {
        return TenantContext.call(tenant, () -> stock.balances(warehouse)).stream().collect(Collectors.toMap(Balance::item, b -> b));
    }

    /** Starts all at one moment and returns what each answered. */
    private static <T> List<T> atOnce(int n, Callable<T>... work) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(n * work.length)) {
            List<Future<T>> answers = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                for (Callable<T> w : work) {
                    answers.add(pool.submit(() -> {
                        start.await();
                        return w.call();
                    }));
                }
            }
            start.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : answers) out.add(f.get(90, TimeUnit.SECONDS));
            return out;
        }
    }

    // --- Registers and shifts ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-register/store-manager")
    void aRegisterSellsForOneStoreAndKeepsItsPrefix() {
        cafe("sale-register");
        TenantContext.run("sale-register", () -> {
            store.insert("Warehouse", Map.of("code", "W9", "title", "Of store 2", "store", "S2"), "fixture");
            store.insert("Warehouse", Map.of("code", "W8", "title", "Closed", "active", false), "fixture");
        });
        String url = "/api/doc/PosRegister";
        Map<String, Object> good = new HashMap<>(Map.of("receipt_prefix", "K9", "title", "x", "store", "S1", "warehouse", "W1"));
        for (String[] c : new String[][] {{"receipt_prefix", "k-1", "pos.register.prefix-invalid"}, {"warehouse", "W9", "pos.register.warehouse-of-another"},
                {"warehouse", "W8", "pos.register.warehouse-inactive"}, {"receipt_prefix", "K1", "doc.already-exists"}}) {
            Map<String, Object> bad = new HashMap<>(good);
            bad.put(c[0], c[1]);
            in("sale-register").body(text(bad)).post(url).then().statusCode(422).body("details.code", contains(c[2]));
        }
        Map<String, Object> noMethod = new HashMap<>(good);
        noMethod.put("takes_cash", false);
        in("sale-register").body(text(noMethod)).post(url).then().statusCode(422).body("details.code", contains("pos.register.no-payment-method"));
        in("sale-register").body(text(good)).post(url).then().statusCode(201).body("name", equalTo("K9")).body("data.takes_vietqr", equalTo(false));
        in("sale-register").body("{\"receipt_prefix\":\"K10\"}").put(url + "/K9").then().statusCode(422).body("details.code", contains("pos.register.prefix-fixed"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-open/cashier")
    void aCashierOpensAShiftOnTheBoundDevice() {
        cafe("sale-open");
        String url = "/api/doc/PosShift";
        Map<String, Object> other = new HashMap<>(opening("K1"));
        other.put("device", "phone");
        in("sale-open").body(text(other)).post(url).then().statusCode(422).body("details.code", contains("pos.shift.device-other"));
        Map<String, Object> negative = new HashMap<>(opening("K1"));
        negative.put("opening_cash", -1);
        in("sale-open").body(text(negative)).post(url).then().statusCode(422).body("details.code", contains("pos.shift.opening-cash-negative"));
        TenantContext.run("sale-open", () -> store.update("PosRegister", "K2", Map.of("active", false, "device", "")));
        in("sale-open").body(text(opening("K2"))).post(url).then().statusCode(422).body("details.code", contains("pos.shift.register-inactive", "pos.shift.device-other"));

        String today = TenantContext.call("sale-open", () -> clock.today()).toString();
        String name = in("sale-open").body(text(opening("K1"))).post(url).then().statusCode(201).body("docstatus", equalTo(0)).body("data.cashier", equalTo(AN))
                .body("data.business_date", equalTo(today)).body("data.store", equalTo("S1")).body("data.warehouse", equalTo("W1"))
                .body("data.takes_vietqr", equalTo(true)).body("data.opened_at", notNullValue()).extract().path("name");
        in("sale-open").body(text(opening("K1"))).post(url).then().statusCode(422).body("details.code", contains("pos.shift.already-open"));
        in("sale-open").post(url + "/" + name + "/submit").then().statusCode(422).body("details.code", contains("pos.shift.not-counted"));
        in("sale-open").body("{\"opening_cash\":1}").put(url + "/" + name).then().statusCode(403);
        in("sale-open").post(url + "/" + name + "/cancel").then().statusCode(403);
        TenantContext.run("sale-open", () -> {
            assertEquals(0, store.get("PosShift", name).orElseThrow().docstatus());
            assertEquals("pos.shift.opening-fixed", assertThrows(DocValidationException.class,
                    () -> store.update("PosShift", name, Map.of("register", "K3"))).messages().getFirst().code());
            assertEquals("1", plain(store.update("PosShift", name, Map.of("opening_cash", 1)).orElseThrow().get("opening_cash")));   // a manager corrects it
            tx.inTenantTx(conn -> { close(name); return null; });
        });
        in("sale-open").body(text(opening("K1"))).post(url).then().statusCode(201);   // the register is free again
    }

    @Test
    void aShiftNeedsTheAccountsForStock() {
        TenantContext.run("sale-noaccounts", () -> {
            store.insert("Warehouse", Map.of("code", "W1", "title", "x"), "fixture");
            store.insert("Store", Map.of("code", "S1", "title", "x", "address", "x"), "fixture");
            register("K1", "S1", "W1");
            assertEquals(List.of("pos.shift.accounts-missing", "pos.shift.pos-accounts-missing"), assertThrows(DocValidationException.class,
                    () -> store.insert("PosShift", opening("K1"), AN)).messages().stream().map(m -> m.code()).toList());
        });
    }

    @Test
    void theBusinessDateIsTheDayInTheTenantsZone() {
        cafe("sale-zone");
        TenantContext.run("sale-zone", () -> {
            store.insert("TenantSettings", Map.of("time_zone", "Pacific/Kiritimati"), "fixture");   // 14 hours ahead of UTC
            Document shift = store.insert("PosShift", opening("K1"), AN);
            assertEquals(LocalDate.now(ZoneId.of("Pacific/Kiritimati")).toString(), shift.getString("business_date"));
            assertTrue(shift.getString("opened_at").endsWith("+14:00"));
        });
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-open2/cashier")
    @SuppressWarnings("unchecked")
    void ofShiftsOpenedAtOnceOneOpens() throws Exception {
        cafe("sale-open2");
        List<Integer> answers = this.<Integer>atOnce(8, () -> in("sale-open2").body(text(opening("K1"))).post("/api/doc/PosShift").statusCode());
        assertEquals(1, answers.stream().filter(s -> s == 201).count(), answers.toString());
        assertEquals(7, answers.stream().filter(s -> s == 422).count(), answers.toString());
    }

    // --- Sales ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-sale/cashier")
    void aSaleTakesItsIngredientsFromStockAndTellsTheCashierNothingAboutThem() {
        cafe("sale-sale");
        String shift = shift("sale-sale", "K1", AN);
        Map<String, Object> sale = sale("sale-sale", shift, "LATTE 2 55000 SIZE:L,SUGAR:NONE", "WATER 1 10000");
        sale.put("payments", List.of(new HashMap<>(Map.of("method", "Cash", "amount", 100_000, "tendered", 200_000)),
                Map.of("method", "VietQR", "amount", 20_000, "confirmed", true)));
        Response answer = send("sale-sale", sale);
        answer.then().statusCode(201).body("name", equalTo(sale.get("receipt_id"))).body("docstatus", equalTo(1)).body("owner", equalTo(AN))
                .body("data.price_check", equalTo("OK")).body("data.book_total", equalTo(120_000)).body("data.tax", equalTo(8148 + 741))
                .body("data.register", equalTo("K1")).body("data.store", equalTo("S1")).body("data.time_differs", equalTo(false))
                .body("data.payments[0].change", equalTo(100_000)).body("data.payments[0].confirmed_by", nullValue())
                .body("data.payments[1].confirmed_by", equalTo(AN)).body("data.payments[1].change", nullValue());
        // Random ids and times can have any digits in them
        String told = answer.asString().replaceAll("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}|\\d{4}-\\d\\d-\\d\\dT[0-9:.]+", "");
        for (String secret : List.of("MILK", "COFFEE", "SUGAR\"", "152", "stock", "cost", "PosSaleCost")) assertFalse(told.contains(secret), secret + " in " + told);

        Document cost = cost("sale-sale", sale);
        // 0.054 kg of coffee at 250000, 0.6 l of milk at 30000, a bottle out of 100 worth 433333
        assertEquals(List.of("COFFEE -0.054 -13500 152", "MILK -0.6 -18000 152", "WATER -1 -4333 152"), rows(cost));
        assertEquals("Complete", cost.getString("stock_check"));
        assertEquals(List.of(), gaps(cost));
        assertEquals("99.4 2982000", inStock("sale-sale", "MILK", "W1"));
        List<String> lines = saved("sale-sale", sale).rows("lines").stream().map(Document.Row::id).toList();
        assertEquals(List.of(lines.get(0), lines.get(0), lines.get(1)), cost.rows("rows").stream().map(r -> r.getString("line")).toList());
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-shot/cashier")
    void aLatteWithAnExtraShotTakesExactlyItsMilkAndCoffee() {
        cafe("sale-shot");
        String shift = shift("sale-shot", "K1", AN);
        Map<String, Object> sale = sale("sale-shot", shift, "LATTE 1 50000 EXTRA:SHOT");
        sold("sale-shot", sale);
        // 200 ml of milk, 18 g of coffee and 9 g more, 10 g of sugar
        assertEquals(List.of("Movement COFFEE -0.027 -6750", "Movement MILK -0.2 -6000", "Movement SUGAR -0.01 -200"), ledger("sale-shot", sale));
        assertEquals("99.8 2994000", inStock("sale-shot", "MILK", "W1"));
        assertEquals("9.973 2493250", inStock("sale-shot", "COFFEE", "W1"));
        assertEquals("100 433333", inStock("sale-shot", "WATER", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-recipe/store-manager")
    void aNewRecipeLeavesEarlierSalesAndTheirReturnsAsTheyWere() {
        cafe("sale-recipe");
        String shift = shift("sale-recipe", "K1", AN);
        Map<String, Object> earlier = sale("sale-recipe", shift, "LATTE 2 45000");
        Document original = sold("sale-recipe", earlier);
        List<String> posted = ledger("sale-recipe", earlier);
        Map<String, Object> written = cost("sale-recipe", earlier).data();
        assertEquals(List.of("Movement COFFEE -0.036 -9000", "Movement MILK -0.4 -12000", "Movement SUGAR -0.02 -400"), posted);

        TenantContext.run("sale-recipe", () -> {
            recipe("", 500, 30, 5);
            stock.post("Test", "DEARER", clock.today(), List.of(received("MILK", "W1", "100", "L", "50000"), received("COFFEE", "W1", "10", "KG", "400000")));
        });
        Map<String, Object> later = sale("sale-recipe", shift, "LATTE 2 45000");
        sold("sale-recipe", later);
        assertEquals(List.of("COFFEE -0.06", "MILK -1", "SUGAR -0.01"),
                cost("sale-recipe", later).rows("rows").stream().map(r -> r.getString("item") + " " + r.getString("quantity")).toList());
        assertEquals(posted, ledger("sale-recipe", earlier));
        assertEquals(written, cost("sale-recipe", earlier).data());

        Map<String, Object> r = giveBack("sale-recipe", shift, original, 0, 2, 90_000, true);
        sold("sale-recipe", r);
        assertEquals(List.of("Movement COFFEE 0.036 9000", "Movement MILK 0.4 12000", "Movement SUGAR 0.02 400"), ledger("sale-recipe", r));
        assertEquals(List.of("COFFEE 0.036 9000 152", "MILK 0.4 12000 152", "SUGAR 0.02 400 152"), rows(cost("sale-recipe", r)));
        assertEquals(posted, ledger("sale-recipe", earlier));
        assertEquals(written, cost("sale-recipe", earlier).data());
    }

    /** {@code kind item quantity value} of every row that a receipt has in the stock ledger itself, by item. */
    private List<String> ledger(String tenant, Map<String, Object> sale) {
        return TenantContext.call(tenant, () -> stock.entries((String) sale.get("receipt_id"), null, null, 100)).stream()
                .map(e -> e.get("kind") + " " + e.get("item") + " " + plain(e.get("qty")) + " " + plain(e.get("value"))).sorted().toList();
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-bad/cashier")
    void aMalformedSaleIsRefused() {
        cafe("sale-bad");
        String shift = shift("sale-bad", "K1", AN);
        Map<Consumer<Map<String, Object>>, String> cases = new LinkedHashMap<>();
        cases.put(s -> s.put("payments", List.of(cash(99_999))), "pos.payment.total-differs payments");
        cases.put(s -> s.put("payments", List.of(cash(100_001))), "pos.payment.total-differs payments");
        cases.put(s -> s.put("payments", List.of()), "pos.payment.total-differs payments");
        cases.put(s -> s.put("payments", List.of(cash(100_000), Map.of("method", "Cash", "amount", 0))), "pos.payment.amount-invalid payments[1].amount");
        cases.put(s -> s.put("payments", List.of(Map.of("method", "Cash", "amount", 100_000, "tendered", 50_000))), "pos.payment.tendered-too-little payments[0].tendered");
        cases.put(s -> s.put("payments", List.of(Map.of("method", "VietQR", "amount", 100_000, "tendered", 200_000, "confirmed", true))), "pos.payment.change-only-from-cash payments[0].tendered");
        cases.put(s -> s.put("payments", List.of(Map.of("method", "VietQR", "amount", 100_000))), "pos.payment.not-confirmed payments[0].confirmed");
        cases.put(s -> s.put("payments", List.of(Map.of("method", "VietQR", "amount", 100_000, "confirmed", true, "confirmed_by", "bank"))), "doctype.field.read-only payments[0].confirmed_by");
        cases.put(s -> s.put("total", 90_000), "pos.sale.total-differs total");
        cases.put(s -> s.put("lines", List.of(new HashMap<>(Map.of("item", "LATTE", "quantity", 2, "unit_price", 45_000, "net", 100_000)))), "pos.sale.line-differs lines[0].net");
        cases.put(s -> s.put("lines", List.of(new HashMap<>(Map.of("item", "LATTE", "quantity", 0, "unit_price", 45_000, "net", 0)))), "pos.sale.quantity-invalid lines[0].quantity");
        cases.put(s -> s.put("lines", List.of(new HashMap<>(Map.of("item", "LATTE", "quantity", 10_001, "unit_price", 10, "net", 100_010)))), "pos.sale.quantity-invalid lines[0].quantity");
        cases.put(s -> s.put("receipt_id", UUID.randomUUID().toString()), "pos.sale.receipt-id-invalid receipt_id");
        cases.put(s -> s.put("receipt_id", uuidV7().toUpperCase()), "pos.sale.receipt-id-invalid receipt_id");
        cases.put(s -> s.put("receipt_number", ((String) s.get("receipt_number")).replace("K1", "K2")), "pos.sale.receipt-number-invalid receipt_number");
        cases.put(s -> s.put("receipt_number", ((String) s.get("receipt_number")).replaceFirst("-\\d+$", "-7")), "pos.sale.receipt-number-invalid receipt_number");
        cases.put(s -> s.put("received_at", "2026-01-01T00:00:00Z"), "doctype.field.read-only received_at");
        cases.forEach((change, expected) -> {
            Map<String, Object> sale = sale("sale-bad", shift, "LATTE 2 50000");
            change.accept(sale);
            refused("sale-bad", sale, expected);
        });
        TenantContext.run("sale-bad", () -> {
            assertEquals(List.of(), store.find("PosSale", Map.of(), 10));
            assertEquals(List.of(), store.find("PosSaleCost", Map.of(), 10));
        });
        assertEquals("100 3000000", inStock("sale-bad", "MILK", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-method/cashier")
    void aShiftTakesThePaymentsItsRegisterTookWhenItOpened() {
        cafe("sale-method");
        TenantContext.run("sale-method", () -> store.update("PosRegister", "K1", Map.of("takes_vietqr", false)));
        String shift = shift("sale-method", "K1", AN);
        TenantContext.run("sale-method", () -> store.update("PosRegister", "K1", Map.of("takes_vietqr", true, "warehouse", "W2")));
        Map<String, Object> sale = sale("sale-method", shift, "WATER 1 10000");
        sale.put("payments", List.of(Map.of("method", "VietQR", "amount", 10_000, "confirmed", true)));
        refused("sale-method", sale, "pos.payment.method-not-taken payments[0].method");
        sold("sale-method", sale("sale-method", shift, "WATER 1 10000"));
        assertEquals("99 429000", inStock("sale-method", "WATER", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-shifts/cashier")
    void aCashierSellsOnlyInTheirOwnOpenShift() {
        cafe("sale-shifts");
        String theirs = shift("sale-shifts", "K2", BINH);
        String own = shift("sale-shifts", "K1", AN);
        refused("sale-shifts", sale("sale-shifts", theirs, "WATER 1 10000"), "pos.sale.not-your-shift shift");
        Map<String, Object> nowhere = sale("sale-shifts", own, "WATER 1 10000");
        nowhere.put("shift", "SHF-NONE");
        refused("sale-shifts", nowhere, "pos.sale.not-your-shift shift");   // the same answer: it does not tell which shifts exist
        TenantContext.run("sale-shifts", () -> tx.inTenantTx(conn -> { close(own); return null; }));
        refused("sale-shifts", sale("sale-shifts", own, "WATER 1 10000"), "pos.shift.closed shift");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-price/cashier")
    void aSaleIsPricedAgainAndNeverRefusedForItsPrice() {
        cafe("sale-price");
        String shift = shift("sale-price", "K1", AN);
        Map<String, Object> tampered = sale("sale-price", shift, "LATTE 1 1000");
        send("sale-price", tampered).then().statusCode(201).body("data.price_check", equalTo("Mismatch")).body("data.total", equalTo(1000)).body("data.book_total", equalTo(45_000));

        Map<String, Object> promoted = sale("sale-price", shift, "LATTE 1 45000");
        promoted.put("price_book", "fake-2");
        send("sale-price", promoted).then().statusCode(201).body("data.price_check", equalTo("Mismatch")).body("data.book_total", equalTo(40_500));
        Map<String, Object> right = sale("sale-price", shift, "LATTE 1 45000");
        right.put("price_book", "fake-2");
        right.put("lines", List.of(Map.of("item", "LATTE", "quantity", 1, "unit_price", 45_000, "discount", 4_500, "net", 40_500, "promotion", "PROMO-1", "tax_rate", 8, "tax", 3_000)));
        right.put("total", 40_500);
        right.put("payments", List.of(cash(40_500)));
        send("sale-price", right).then().statusCode(201).body("data.price_check", equalTo("OK")).body("data.discount", equalTo(4_500));

        Map<String, Object> wrongTax = sale("sale-price", shift, "LATTE 1 45000");   // the total is right and the VAT in it is not
        wrongTax.put("lines", List.of(Map.of("item", "LATTE", "quantity", 1, "unit_price", 45_000, "net", 45_000, "tax_rate", 10, "tax", 4_091)));
        send("sale-price", wrongTax).then().statusCode(201).body("data.price_check", equalTo("Mismatch")).body("data.book_total", equalTo(45_000));

        for (String version : new String[] {"gone", null}) {
            Map<String, Object> unknown = sale("sale-price", shift, "LATTE 1 45000");
            unknown.put("price_book", version);
            send("sale-price", unknown).then().statusCode(201).body("data.price_check", equalTo("UnknownBook")).body("data.book_total", nullValue());
            assertEquals("Complete", cost("sale-price", unknown).getString("stock_check"));
        }
        Map<String, Object> options = sale("sale-price", shift, "LATTE 1 45000 PEARLS:YES");
        send("sale-price", options).then().statusCode(201).body("data.price_check", equalTo("NotPriceable")).body("data.book_total", nullValue());
        assertEquals(List.of("LATTE OptionsUnknown"), gaps(cost("sale-price", options)));
        assertEquals(3, rows(cost("sale-price", options)).size());   // the plain drink is taken all the same
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-rules/cashier")
    void aBookWithUnknownPriceRulesIsAReasonOfItsOwnAndTheSaleIsKept() {
        cafe("sale-rules");
        String shift = shift("sale-rules", "K1", AN);
        Map<String, Object> plain = sale("sale-rules", shift, "LATTE 1 45000");
        Map<String, Object> options = sale("sale-rules", shift, "LATTE 1 45000 SUGAR:NONE");
        for (Map<String, Object> sale : List.of(plain, options)) {
            sale.put("price_book", "fake-rules");
            send("sale-rules", sale).then().statusCode(201).body("docstatus", equalTo(1)).body("data.price_check", equalTo("UnknownRules"))
                    .body("data.total", equalTo(45_000)).body("data.book_total", nullValue());
            assertEquals(3, rows(cost("sale-rules", sale)).size());   // the plain drink left stock
        }
        assertEquals(List.of(), gaps(cost("sale-rules", plain)));
        assertEquals(List.of("LATTE OptionsUnknown"), gaps(cost("sale-rules", options)));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-lines/cashier")
    void aSaleHasAtMostTwoHundredLines() {
        cafe("sale-lines");
        String shift = shift("sale-lines", "K1", AN);
        String[] lines = IntStream.range(0, 201).mapToObj(i -> "WATER 1 10000").toArray(String[]::new);
        refused("sale-lines", sale("sale-lines", shift, lines), "pos.sale.lines-too-many lines");
        in("sale-lines").body(text(sale("sale-lines", shift, lines))).post("/api/doc/PosSale").then().statusCode(422).body("details.code", contains("pos.sale.lines-too-many"));
        Map<String, Object> most = sale("sale-lines", shift, Arrays.copyOf(lines, 200));
        send("sale-lines", most).then().statusCode(201).body("data.price_check", equalTo("OK"));
        assertEquals(200, cost("sale-lines", most).rows("rows").size());
        assertEquals("-100", inStock("sale-lines", "WATER", "W1").split(" ")[0]);
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-book/cashier")
    void aSaleIsPricedWithTheBookThatItsTillHad() {
        cafe("sale-book");
        String promotion = TenantContext.call("sale-book", () -> {
            store.insert("Company", Map.of("legal_name", "Cafe", "tax_code", "0100000000", "address", "x", "tax_method", "Deduction"), "fixture");
            List<Map<String, Object>> latte = List.of(Map.of("item", "LATTE"));
            store.insert("ModifierGroup", Map.of("code", "SIZE", "title", "Size", "min_choices", 1, "applies_to", latte, "options",
                    List.of(Map.of("code", "M", "title", "M"), Map.of("code", "L", "title", "L", "price_change", 10_000, "size", "L"))), "fixture");
            store.insert("ModifierGroup", Map.of("code", "SUGAR", "title", "Sugar", "applies_to", latte, "options", List.of(Map.of("code", "NONE", "title", "None")),
                    "effects", List.of(Map.of("option", "NONE", "item", "SUGAR", "share", 0))), "fixture");
            return store.submit("PosPromotion", store.insert("PosPromotion", Map.of("title", "Offer", "kind", "PercentOff", "percent", 10, "applies_to", latte,
                    "start_date", clock.today().minusDays(1).toString()), "fixture").name()).orElseThrow().name();
        });
        String version = in("sale-book").body("{}").post("/api/doc/PosPriceBook").then().statusCode(201).extract().path("name");
        String shift = shift("sale-book", "K1", AN);
        TenantContext.run("sale-book", () -> store.update("Item", "LATTE", Map.of("sale_price", 60_000)));   // the till is offline and does not know
        String newer = in("sale-book").body("{}").post("/api/doc/PosPriceBook").then().statusCode(201).extract().path("name");

        for (String book : List.of(version, newer)) {
            Map<String, Object> sale = sale("sale-book", shift, "WATER 1 10000");
            sale.put("price_book", book);
            sale.put("lines", List.of(Map.of("item", "LATTE", "options", "SIZE:L,SUGAR:NONE", "quantity", 2, "unit_price", 55_000, "discount", 11_000, "net", 99_000,
                    "promotion", promotion, "tax_rate", 8, "tax", 7_333), line("WATER 1 10000")));
            sale.put("total", 109_000);
            sale.put("payments", List.of(cash(109_000)));
            send("sale-book", sale).then().statusCode(201).body("data.price_check", equalTo(book.equals(version) ? "OK" : "Mismatch"))
                    .body("data.book_total", equalTo(book.equals(version) ? 109_000 : 136_000));
            Document cost = cost("sale-book", sale);
            assertEquals(List.of("COFFEE -0.054", "MILK -0.6", "WATER -1"), cost.rows("rows").stream().map(r -> r.getString("item") + " " + r.getString("quantity")).toList());
            assertEquals("Complete", cost.getString("stock_check"));
        }
        Map<String, Object> noSize = sale("sale-book", shift, "LATTE 1 45000");
        noSize.put("price_book", version);
        send("sale-book", noSize).then().statusCode(201).body("data.price_check", equalTo("NotPriceable"));

        // The server went back to a release that does not have the rules of this book
        TenantContext.run("sale-book", () -> {
            Document book = store.get("PosPriceBook", version).orElseThrow();
            Map<String, Object> content = new HashMap<>();
            ((Map<?, ?>) book.get("content")).forEach((k, v) -> content.put(k.toString(), v));
            content.put("rules", 2);
            store.updateSystemFields("PosPriceBook", version, book.version(), Map.of("content", content)).orElseThrow();
        });
        Map<String, Object> otherRules = sale("sale-book", shift, "LATTE 1 55000 SIZE:L", "WATER 1 10000");
        otherRules.put("price_book", version);
        send("sale-book", otherRules).then().statusCode(201).body("docstatus", equalTo(1)).body("data.price_check", equalTo("UnknownRules")).body("data.book_total", nullValue());
        Document cost = cost("sale-book", otherRules);
        assertEquals(List.of("COFFEE -0.018", "MILK -0.2", "WATER -1"), cost.rows("rows").stream().filter(r -> !r.getString("item").equals("SUGAR"))
                .map(r -> r.getString("item") + " " + r.getString("quantity")).toList());
        assertEquals(List.of("LATTE OptionsUnknown"), gaps(cost));
        TenantContext.run("sale-book", () -> assertEquals(List.of(otherRules.get("receipt_id")),
                store.find("PosSale", Map.of("price_check", "UnknownRules"), 10).stream().map(Document::name).toList()));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-novat/cashier")
    void aLineWithoutVatAgreesWithABookThatHasNone() {
        cafe("sale-novat");
        TenantContext.run("sale-novat", () -> {
            store.insert("Company", Map.of("legal_name", "Cafe", "tax_code", "0100000000", "address", "x", "tax_method", "Deduction"), "fixture");
            store.insert("TaxCategory", Map.of("code", "EXEMPT", "receipt_label", "No VAT", "treatment", "Exempt"), "fixture");
            store.update("Item", "WATER", Map.of("tax_category", "EXEMPT"));
        });
        String shift = shift("sale-novat", "K1", AN);
        String deduction = in("sale-novat").body("{}").post("/api/doc/PosPriceBook").then().statusCode(201).extract().path("name");
        TenantContext.run("sale-novat", () -> store.update("Company", "company", Map.of("tax_method", "Direct")));
        String direct = in("sale-novat").body("{}").post("/api/doc/PosPriceBook").then().statusCode(201).extract().path("name");

        checked("sale-novat", shift, deduction, withoutVat("WATER 1 10000"), "OK");
        checked("sale-novat", shift, deduction, line("LATTE 1 45000"), "OK");
        checked("sale-novat", shift, deduction, withoutVat("LATTE 1 45000"), "Mismatch");
        Map<String, Object> zero = withoutVat("WATER 1 10000");
        zero.put("tax_rate", 0);
        checked("sale-novat", shift, deduction, zero, "Mismatch");   // taxed at 0 % is not the same as exempt
        checked("sale-novat", shift, direct, withoutVat("LATTE 1 45000"), "OK");
        checked("sale-novat", shift, direct, line("LATTE 1 45000"), "Mismatch");
    }

    private void checked(String tenant, String shift, String book, Map<String, Object> line, String expected) {
        Map<String, Object> sale = sale(tenant, shift, "WATER 1 " + line.get("net"));
        sale.put("price_book", book);
        sale.put("lines", List.of(line));
        send(tenant, sale).then().statusCode(201).body("data.price_check", equalTo(expected)).body("data.lines[0].tax_rate", equalTo(line.get("tax_rate")));
    }

    private static Map<String, Object> withoutVat(String text) {
        Map<String, Object> line = line(text);
        line.remove("tax_rate");
        line.remove("tax");
        return line;
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-time/cashier")
    void aWrongClockIsFlaggedAndALateSaleIsNot() {
        cafe("sale-time");
        TenantContext.run("sale-time", () -> store.insert("TenantSettings", Map.of("time_zone", "Asia/Ho_Chi_Minh"), "fixture"));
        String shift = shift("sale-time", "K1", AN);
        TenantContext.run("sale-time", () -> {   // opened well before the sales below, and the one that says otherwise is marked
            Document s = store.get("PosShift", shift).orElseThrow();
            store.updateSystemFields("PosShift", shift, s.version(), Map.of("opened_at", OffsetDateTime.now(ZoneId.of("UTC")).minusHours(11).toString())).orElseThrow();
        });
        for (int[] c : new int[][] {{-651, 0}, {-669, 0}, {-671, 1}}) {
            Map<String, Object> sale = sale("sale-time", shift, "WATER 1 10000");
            sale.put("device_time", OffsetDateTime.now(ZoneId.of("UTC")).plusMinutes(c[0]).toString());
            send("sale-time", sale).then().statusCode(201).body("data.time_differs", equalTo(c[1] == 1));
        }
        for (int minutes : new int[] {-600, -11, 9, 11}) {   // sold ten hours before it arrived, or after
            OffsetDateTime at = OffsetDateTime.now(ZoneId.of("UTC")).plusMinutes(minutes);
            Map<String, Object> sale = sale("sale-time", shift, "WATER 1 10000");
            sale.put("device_time", at.toString());
            send("sale-time", sale).then().statusCode(201).body("data.time_differs", equalTo(minutes > 10));
            Document saved = saved("sale-time", sale);
            assertEquals(at.toInstant(), OffsetDateTime.parse(saved.getString("device_time")).toInstant());
            assertTrue(Duration.between(OffsetDateTime.parse(saved.getString("received_at")), OffsetDateTime.now()).abs().toSeconds() < 60);
            assertEquals(at.atZoneSameInstant(ZoneId.of("Asia/Ho_Chi_Minh")).toLocalDateTime(), FakePriceBooks.PRICED_AT.get("S1"));   // promotions run by the shop's clock
        }
        for (int offset : new int[] {-601, -600, 0, 600, 601}) {
            Map<String, Object> sale = sale("sale-time", shift, "WATER 1 10000");
            sale.put("clock_offset", offset);
            OffsetDateTime at = OffsetDateTime.parse(sale.get("device_time").toString());
            send("sale-time", sale).then().statusCode(201).body("data.time_differs", equalTo(Math.abs(offset) > 600)).body("data.clock_offset", equalTo(offset));
            assertEquals(at.atZoneSameInstant(ZoneId.of("Asia/Ho_Chi_Minh")).toLocalDateTime(), FakePriceBooks.PRICED_AT.get("S1"));   // the offset is taken off already
            send("sale-time", sale).then().statusCode(200).header("Idempotent-Replay", equalTo("true"));
        }
        Map<String, Object> lost = sale("sale-time", shift, "WATER 1 10000");
        lost.put("clock_offset", -1_780_000_000);   // a device that lost its clock still sells
        send("sale-time", lost).then().statusCode(201).body("data.time_differs", equalTo(true));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-years/cashier")
    void aTimeThatNoDeviceHasIsRefused() {
        cafe("sale-years");
        String shift = shift("sale-years", "K1", AN);
        for (String time : List.of("+999999999-12-31T23:59:59-18:00", "-999999999-01-01T00:00:00+18:00", "+10000-01-01T00:00:00Z", "1899-12-31T23:59:59Z")) {
            Map<String, Object> sale = sale("sale-years", shift, "WATER 1 10000");
            sale.put("device_time", time);
            refused("sale-years", sale, "pos.sale.device-time-invalid device_time");
        }
        Map<String, Object> last = sale("sale-years", shift, "WATER 1 10000");
        last.put("device_time", "9999-12-31T23:59:59-18:00");
        send("sale-years", last).then().statusCode(201).body("data.time_differs", equalTo(true));
    }

    // --- Stock that cannot be taken ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-gaps/cashier")
    void whatHasNoRecipeIsSoldAndWrittenDownForTheManager() {
        cafe("sale-gaps");
        String shift = shift("sale-gaps", "K1", AN);
        Map<String, Object> sale = sale("sale-gaps", shift, "TEA 1 20000", "WATER 1 10000");
        assertFalse(send("sale-gaps", sale).then().statusCode(201).extract().asString().contains("NoRecipe"));
        Document cost = cost("sale-gaps", sale);
        assertEquals("Incomplete", cost.getString("stock_check"));
        assertEquals(List.of("TEA NoRecipe"), gaps(cost));
        assertEquals(List.of("WATER -1 -4333 152"), rows(cost));
        for (int i = 0; i < 5; i++) sold("sale-gaps", sale("sale-gaps", shift, "WATER 50 10000"));   // more than there is
        assertTrue(inStock("sale-gaps", "WATER", "W1").startsWith("-151 -"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-refused/cashier")
    void aSaleTheLedgerWillNeverTakeIsKeptAndFlagged() {
        cafe("sale-refused");
        String shift = shift("sale-refused", "K1", AN);
        TenantContext.run("sale-refused", () -> store.update("Warehouse", "W1", Map.of("active", false)));
        Map<String, Object> sale = sale("sale-refused", shift, "LATTE 1 45000");
        String answer = send("sale-refused", sale).then().statusCode(201).body("docstatus", equalTo(1)).body("data.price_check", equalTo("OK")).extract().asString();
        for (String secret : List.of("MILK", "W1", "warehouse", "efused\"")) assertFalse(answer.contains(secret), answer);
        Document cost = cost("sale-refused", sale);
        assertEquals("Refused", cost.getString("stock_check"));
        assertTrue(cost.getString("refusal").contains("W1"));
        assertEquals(List.of("COFFEE Refused 0.018 KG", "MILK Refused 0.2 L", "SUGAR Refused 0.01 KG"), gaps(cost));
        assertEquals(List.of(), rows(cost));
        assertEquals("100 3000000", inStock("sale-refused", "MILK", "W1"));

        // A balance the ledger cannot keep is found after its locks are taken
        TenantContext.run("sale-refused", () -> {
            store.update("Warehouse", "W1", Map.of("active", true));
            item("ICE", "BOTTLE", true, 1, null);
            stock.post("Test", "HUGE", clock.today(), List.of(Movement.issued("1", "ICE", "W1", new BigDecimal("999999990000"), "BOTTLE")));
        });
        Map<String, Object> much = sale("sale-refused", shift, "ICE 10000 1", "LATTE 1 45000");
        send("sale-refused", much).then().statusCode(201);
        assertEquals("Refused", cost("sale-refused", much).getString("stock_check"));
        assertEquals("100 3000000", inStock("sale-refused", "MILK", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-retry/cashier")
    void aSaleThatMeetsAChangingItemIsSentAgain() throws Exception {
        cafe("sale-retry");
        String shift = shift("sale-retry", "K1", AN);
        TenantContext.run("sale-retry", () -> {
            item("CREAM", "L", true, 0, "ML");   // has never moved, so its unit can still change
            String name = store.insert("Recipe", Map.of("item", "TEA", "ingredients", List.of(Map.of("item", "CREAM", "quantity", 1, "unit", "L"))), "fixture").name();
            store.submit("Recipe", name);
        });
        Map<String, Object> sale = sale("sale-retry", shift, "TEA 1 20000");
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> manager = pool.submit(() -> TenantContext.run("sale-retry", () -> tx.inTenantTx(conn -> {
                store.update("Item", "CREAM", Map.of("stock_unit", "ML", "units", List.of(Map.of("unit", "L", "factor", 1000))));
                changed.countDown();
                assertTrue(commit.await(30, TimeUnit.SECONDS));
                return null;
            })));
            assertTrue(changed.await(30, TimeUnit.SECONDS));
            Future<Response> waiting = pool.submit(() -> send("sale-retry", sale));
            assertThrows(TimeoutException.class, () -> waiting.get(1, TimeUnit.SECONDS));   // has read the recipe and waits for the item
            commit.countDown();
            manager.get(30, TimeUnit.SECONDS);
            Response busy = waiting.get(30, TimeUnit.SECONDS);
            busy.then().statusCode(503).header("Retry-After", equalTo("2")).body("code", equalTo("pos.sale.busy")).body("params.size()", equalTo(0));
            assertFalse(busy.asString().contains("CREAM"));
        } finally {
            commit.countDown();
        }
        assertTrue(TenantContext.call("sale-retry", () -> store.get("PosSale", (String) sale.get("receipt_id"))).isEmpty());
        send("sale-retry", sale).then().statusCode(201);
        assertEquals(List.of("CREAM -1000 0 152"), rows(cost("sale-retry", sale)));
    }

    // --- Sent more than once ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-again/cashier")
    @SuppressWarnings("unchecked")
    void aSaleSentAgainIsOneSale() throws Exception {
        cafe("sale-again");
        String shift = shift("sale-again", "K1", AN);
        Map<String, Object> thrice = sale("sale-again", shift, "WATER 1 10000");
        send("sale-again", thrice).then().statusCode(201);
        for (int i = 0; i < 2; i++) send("sale-again", thrice).then().statusCode(200).header("Idempotent-Replay", equalTo("true")).body("name", equalTo(thrice.get("receipt_id")));
        Map<String, Object> parallel = sale("sale-again", shift, "WATER 1 10000");
        List<Integer> answers = this.<Integer>atOnce(10, () -> send("sale-again", parallel).statusCode());
        assertEquals(1, answers.stream().filter(s -> s == 201).count(), answers.toString());
        assertEquals(9, answers.stream().filter(s -> s == 200).count(), answers.toString());
        Map<String, Object> keyless = sale("sale-again", shift, "WATER 1 10000");   // the receipt's name is enough
        answers = this.<Integer>atOnce(10, () -> in("sale-again").body(text(keyless)).post("/api/doc/PosSale?submit=true").statusCode());
        assertEquals(1, answers.stream().filter(s -> s == 201).count(), answers.toString());
        assertEquals(9, answers.stream().filter(s -> s == 422).count(), answers.toString());
        assertEquals("97 420334", inStock("sale-again", "WATER", "W1"));
        TenantContext.run("sale-again", () -> assertEquals(3, store.find("PosSaleCost", Map.of("shift", shift), 10).size()));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-number/cashier")
    @SuppressWarnings("unchecked")
    void aReceiptNumberIsUsedOnce() throws Exception {
        cafe("sale-number");
        String shift = shift("sale-number", "K1", AN);
        Map<String, Object> first = sale("sale-number", shift, "WATER 1 10000");
        Map<String, Object> second = sale("sale-number", shift, "LATTE 1 45000");   // nothing in common that one could wait for
        second.put("receipt_number", first.get("receipt_number"));
        List<Response> answers = this.<Response>atOnce(1, () -> send("sale-number", first), () -> send("sale-number", second));
        assertEquals(List.of(201, 422), answers.stream().map(Response::statusCode).sorted().toList());
        answers.stream().filter(r -> r.statusCode() == 422).forEach(r -> r.then().body("details.code", contains("pos.sale.receipt-number-taken")));
        TenantContext.run("sale-number", () -> assertEquals(1, store.find("PosSale", Map.of("receipt_number", (String) first.get("receipt_number")), 10).size()));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-draft2/cashier")
    @SuppressWarnings("unchecked")
    void aDraftSubmittedSeveralTimesAtOnceCountsOnceAndSaysSo() throws Exception {
        cafe("sale-draft2");
        String shift = shift("sale-draft2", "K1", AN);
        for (int round = 0; round < 3; round++) {
            Map<String, Object> sale = sale("sale-draft2", shift, "WATER 1 10000");
            in("sale-draft2").body(text(sale)).post("/api/doc/PosSale").then().statusCode(201);
            List<Response> answers = this.<Response>atOnce(6, () -> in("sale-draft2").post("/api/doc/PosSale/" + sale.get("receipt_id") + "/submit"));
            assertEquals(1, answers.stream().filter(a -> a.statusCode() == 200).count());
            for (Response a : answers) {
                if (a.statusCode() == 200) continue;
                assertEquals(422, a.statusCode());
                List<String> codes = a.path("details.code");   // the second one is the kernel's, to whoever came after it was done
                assertTrue(List.of("pos.sale.already-submitted", "doc.submitted-immutable").contains(codes.getFirst()), a.asString());
            }
        }
        assertEquals("97 420334", inStock("sale-draft2", "WATER", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = {"/tenants/sale-broken/cashier", "/tenants/sale-broken/admin"})
    void aSaleThatOnlyARepairOfTheSystemCanSaveIsNotSentForever() {
        cafe("sale-broken");
        String shift = shift("sale-broken", "K1", AN);
        given().header("X-Astra-Tenant", "sale-broken").contentType("text/plain").body("fields: { add: [ { name: shelf, type: Data, required: true } ] }")
                .put("/api/overlay/PosSaleCost").then().statusCode(200);
        Map<String, Object> sale = sale("sale-broken", shift, "WATER 1 10000");
        Response answer = send("sale-broken", sale);
        answer.then().statusCode(422).header("Retry-After", nullValue()).body("details.code", contains("pos.sale.not-saved"));
        for (String secret : List.of("shelf", "ost", "WATER")) assertFalse(answer.asString().contains(secret), answer.asString());
        assertEquals("100 433333", inStock("sale-broken", "WATER", "W1"));
        assertTrue(TenantContext.call("sale-broken", () -> store.get("PosSale", (String) sale.get("receipt_id"))).isEmpty());
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-counter/store-manager")
    void aNewShiftCountsOnFromTheReceiptsOfTheDay() {
        cafe("sale-counter");
        String first = shift("sale-counter", "K1", BINH);
        assertEquals("1", plain(firstCounter("sale-counter", first)));
        for (int counter : new int[] {12, 10_007, 9_999}) {   // the highest is neither the last to arrive nor the last as text
            Map<String, Object> sale = numbered("sale-counter", first, counter);
            TenantContext.run("sale-counter", () -> store.submit("PosSale", store.insert("PosSale", sale, BINH).name()));
        }
        String other = shift("sale-counter", "K2", AN);
        assertEquals("1", plain(firstCounter("sale-counter", other)));   // every register counts for itself
        TenantContext.run("sale-counter", () -> tx.inTenantTx(conn -> { close(first); return null; }));

        Map<String, Object> asked = new HashMap<>(opening("K1"));
        asked.put("first_counter", 1);
        in("sale-counter").body(text(asked)).post("/api/doc/PosShift").then().statusCode(422).body("details.code", contains("doctype.field.read-only"));
        String second = in("sale-counter").body(text(opening("K1"))).post("/api/doc/PosShift").then().statusCode(201)   // another cashier, and an empty tablet
                .body("data.first_counter", equalTo(10_008)).extract().path("name");
        sold("sale-counter", numbered("sale-counter", second, 10_008));
        refused("sale-counter", numbered("sale-counter", second, 12), "pos.sale.receipt-number-taken receipt_number");

    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-far/cashier")
    void neitherADraftNorAnAbsurdNumberUsesUpTheNumbersOfARegister() {
        cafe("sale-far");
        String url = "/api/doc/PosSale";
        String first = shift("sale-far", "K1", AN);
        sold("sale-far", numbered("sale-far", first, 5));
        refused("sale-far", numbered("sale-far", first, 100_002), "pos.sale.receipt-number-too-high receipt_number");
        in("sale-far").body(text(numbered("sale-far", first, 999_999_999))).post(url).then().statusCode(422).body("details.code", contains("pos.sale.receipt-number-too-high"));
        in("sale-far").body(text(numbered("sale-far", first, 100_001))).post(url).then().statusCode(201);   // the highest there can be, and only a draft
        TenantContext.run("sale-far", () -> tx.inTenantTx(conn -> { close(first); return null; }));
        String second = shift("sale-far", "K1", AN);
        assertEquals("6", plain(firstCounter("sale-far", second)));

        // A draft does not hold its number, and learns that when it is submitted
        Map<String, Object> draft = numbered("sale-far", second, 6);
        in("sale-far").body(text(draft)).post(url).then().statusCode(201);
        sold("sale-far", numbered("sale-far", second, 6));
        in("sale-far").post(url + "/" + draft.get("receipt_id") + "/submit").then().statusCode(422).body("details.code", contains("pos.sale.receipt-number-taken"));
        assertEquals("98 424667", inStock("sale-far", "WATER", "W1"));

        // The limit counts from where the shift began
        sold("sale-far", numbered("sale-far", second, 100_006));
        refused("sale-far", numbered("sale-far", second, 100_007), "pos.sale.receipt-number-too-high receipt_number");
    }

    private Object firstCounter(String tenant, String shift) {
        return TenantContext.call(tenant, () -> store.get("PosShift", shift)).orElseThrow().get("first_counter");
    }

    private Map<String, Object> numbered(String tenant, String shift, int counter) {
        Map<String, Object> sale = sale(tenant, shift, "WATER 1 10000");
        sale.put("receipt_number", ((String) sale.get("receipt_number")).replaceFirst("\\d+$", "%04d".formatted(counter)));
        return sale;
    }

    // --- Returns ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-return/store-manager")
    void returnsGiveBackExactlyWhatWasSoldToTheLastDong() {
        cafe("sale-return");
        String shift = shift("sale-return", "K1", AN);
        Map<String, Object> sale = sale("sale-return", shift, "WATER 3 10000");
        sale.put("lines", List.of(Map.of("item", "WATER", "quantity", 3, "unit_price", 10_000, "discount", 5_000, "net", 25_000, "tax_rate", 8, "tax", 1_852)));
        sale.put("total", 25_000);
        sale.put("payments", List.of(cash(25_000)));
        Document original = sold("sale-return", sale);
        assertEquals("97 420333", inStock("sale-return", "WATER", "W1"));   // 3 of 100 worth 433333 left at 13000
        // Another purchase changes what a bottle costs today, not what these three cost
        TenantContext.run("sale-return", () -> stock.post("Test", "DEARER", clock.today(), List.of(received("WATER", "W1", "3", "BOTTLE", "9000"))));

        refused("sale-return", giveBack("sale-return", shift, original, 0, 1, 8_334, null), "pos.payment.total-differs payments");
        long[] money = {8_333, 8_333, 8_334};
        List<String> back = new ArrayList<>();
        long tax = 0;
        for (long refund : money) {
            Map<String, Object> r = giveBack("sale-return", shift, original, 0, 1, refund, null);
            Document saved = sold("sale-return", r);
            assertEquals(plain(refund), plain(saved.get("total")));
            assertEquals("true", saved.rows("lines").getFirst().getString("restock"));   // a bottle goes back on the shelf
            assertEquals(plain(10_000 - refund), plain(saved.get("discount")));
            tax += Long.parseLong(plain(saved.get("tax")));
            back.addAll(rows(cost("sale-return", r)));
        }
        assertEquals(1_852, tax);
        assertEquals(List.of("WATER 1 4333 152", "WATER 1 4333 152", "WATER 1 4334 152"), back);
        assertEquals("103 460333", inStock("sale-return", "WATER", "W1"));   // 420333 + 27000 + 13000
        refused("sale-return", giveBack("sale-return", shift, original, 0, 1, 1, null), "pos.return.too-many-pieces lines[0].quantity");
        for (String url : List.of("/cancel", "/amend")) in("sale-return").post("/api/doc/PosSale/" + original.name() + url).then().statusCode(not(equalTo(200)));
        TenantContext.run("sale-return", () -> assertEquals("pos.sale.no-cancel",
                assertThrows(DocValidationException.class, () -> store.cancel("PosSale", original.name())).messages().getFirst().code()));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-large/store-manager")
    void whatWasSoldCanGoBackHoweverManyRowsItTakes() {
        cafe("sale-large");
        String shift = shift("sale-large", "K1", AN);
        String[] lines = IntStream.range(0, 200).mapToObj(i -> i == 0 ? "WATER 10000 10" : "WATER 2 10000").toArray(String[]::new);
        Document original = sold("sale-large", sale("sale-large", shift, lines));
        String before = inStock("sale-large", "WATER", "W1");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Document.Row line : original.rows("lines").subList(1, 200)) {   // of every two bottles one is whole and one is broken
            for (boolean restock : new boolean[] {true, false}) rows.add(Map.of("item", "WATER", "original_line", line.id(), "quantity", 1, "restock", restock));
        }
        rows.add(Map.of("item", "WATER", "original_line", original.rows("lines").getFirst().id(), "quantity", 10_000, "restock", false));
        Map<String, Object> r = giveBack("sale-large", shift, original, 0, 1, 199 * 20_000 + 100_000, null);
        r.put("lines", rows);
        assertEquals(399, sold("sale-large", r).rows("lines").size());
        assertEquals(199, cost("sale-large", r).rows("rows").stream().filter(x -> x.getString("kind").equals("Movement")).count());
        assertEquals(199, new BigDecimal(inStock("sale-large", "WATER", "W1").split(" ")[0]).subtract(new BigDecimal(before.split(" ")[0])).intValueExact());

        Document small = sold("sale-large", sale("sale-large", shift, "WATER 2 10000"));
        sold("sale-large", giveBack("sale-large", shift, small, 0, 1, 10_000, null));
        refused("sale-large", giveBack("sale-large", shift, small, 0, Integer.MAX_VALUE, 10_000, null), "pos.return.too-many-pieces lines[0].quantity");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-restock/store-manager")
    void aMadeDrinkIsNotRestockedUnlessSomebodySaysSo() {
        cafe("sale-restock");
        String shift = shift("sale-restock", "K1", AN);
        Document original = sold("sale-restock", sale("sale-restock", shift, "LATTE 3 45000", "WATER 2 10000"));
        assertEquals("99.4 2982000", inStock("sale-restock", "MILK", "W1"));
        Map<String, Object> plain = giveBack("sale-restock", shift, original, 0, 1, 45_000, null);
        assertEquals("false", sold("sale-restock", plain).rows("lines").getFirst().getString("restock"));
        assertEquals(List.of(), rows(cost("sale-restock", plain)));
        assertEquals("99.4 2982000", inStock("sale-restock", "MILK", "W1"));

        // Two rows for one line: one drink was never made, the other was
        Map<String, Object> both = giveBack("sale-restock", shift, original, 0, 1, 90_000, true);
        String line = original.rows("lines").getFirst().id();
        both.put("lines", List.of(Map.of("item", "LATTE", "original_line", line, "quantity", 1, "restock", true), Map.of("item", "LATTE", "original_line", line, "quantity", 1)));
        sold("sale-restock", both);
        assertEquals("99.6 2988000", inStock("sale-restock", "MILK", "W1"));
        Map<String, Object> again = giveBack("sale-restock", shift, original, 1, 1, 10_000, false);   // the bottle broke
        sold("sale-restock", again);
        assertEquals(List.of(), rows(cost("sale-restock", again)));

        Map<String, Object> wrongItem = giveBack("sale-restock", shift, original, 1, 1, 10_000, null);
        wrongItem.put("lines", List.of(Map.of("item", "WATER", "original_line", line, "quantity", 1)));
        refused("sale-restock", wrongItem, "pos.return.line-unknown lines[0].original_line");
        refused("sale-restock", giveBack("sale-restock", shift, saved("sale-restock", again), 0, 1, 10_000, null), "pos.return.not-a-sale original");   // a return of a return
        Map<String, Object> notAReturn = sale("sale-restock", shift, "WATER 1 10000");
        notAReturn.put("original", original.name());
        refused("sale-restock", notAReturn, "pos.sale.only-for-returns original");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-draft/store-manager")
    void aDraftShowsWhatAReturnWillPay() {
        cafe("sale-draft");
        String shift = shift("sale-draft", "K1", BINH);   // the cashier's drawer pays, the manager decides
        Map<String, Object> sale = sale("sale-draft", shift, "WATER 2 10000");
        Document original = TenantContext.call("sale-draft", () -> store.submit("PosSale", store.insert("PosSale", sale, BINH).name())).orElseThrow();
        send("sale-draft", sale("sale-draft", shift, "WATER 1 10000")).then().statusCode(201).body("data.sent_by", equalTo(AN)).body("data.cashier", equalTo(BINH));   // a manager's sale says whose it is
        Map<String, Object> r = giveBack("sale-draft", shift, original, 0, 2, 0, null);
        String url = "/api/doc/PosSale";
        in("sale-draft").body(text(r)).post(url).then().statusCode(201).body("docstatus", equalTo(0)).body("data.total", equalTo(20_000)).body("data.lines[0].net", equalTo(20_000));
        assertEquals("97 420333", inStock("sale-draft", "WATER", "W1"));
        in("sale-draft").body(text(Map.of("payments", List.of(cash(20_000))))).put(url + "/" + r.get("receipt_id")).then().statusCode(200);
        in("sale-draft").post(url + "/" + r.get("receipt_id") + "/submit").then().statusCode(200).body("docstatus", equalTo(1)).body("owner", equalTo(AN));
        assertEquals("99 429000", inStock("sale-draft", "WATER", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-race/store-manager")
    @SuppressWarnings("unchecked")
    void twoReturnsOfOneLineAtOnceDoNotRefundItTwice() throws Exception {
        cafe("sale-race");
        String shift = shift("sale-race", "K1", AN);
        for (int round = 0; round < 5; round++) {
            Document original = sold("sale-race", sale("sale-race", shift, "WATER 1 10000"));
            Map<String, Object> one = giveBack("sale-race", shift, original, 0, 1, 10_000, null);
            Map<String, Object> two = giveBack("sale-race", shift, original, 0, 1, 10_000, null);
            List<Response> answers = this.<Response>atOnce(1, () -> send("sale-race", one), () -> send("sale-race", two));
            assertEquals(List.of(201, 422), answers.stream().map(Response::statusCode).sorted().toList());
            answers.stream().filter(a -> a.statusCode() == 422).forEach(a -> a.then().body("details.code", contains("pos.return.too-many-pieces")));
        }
        assertEquals("100 433333", inStock("sale-race", "WATER", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-unstocked/store-manager")
    void whatIsNoLongerStockedDoesNotKeepTheOtherGoodsOut() {
        cafe("sale-unstocked");
        TenantContext.run("sale-unstocked", () -> {
            item("JUICE", "BOTTLE", true, 15_000, null);
            stock.post("Test", "JUICE", clock.today(), List.of(received("JUICE", "W1", "1", "BOTTLE", "8000")));
        });
        String shift = shift("sale-unstocked", "K1", AN);
        Document original = sold("sale-unstocked", sale("sale-unstocked", shift, "JUICE 1 15000", "WATER 2 10000"));
        TenantContext.run("sale-unstocked", () -> store.update("Item", "JUICE", Map.of("stocked", false)));   // the last one is sold
        Map<String, Object> r = giveBack("sale-unstocked", shift, original, 0, 1, 35_000, true);
        r.put("lines", List.of(Map.of("item", "JUICE", "original_line", original.rows("lines").get(0).id(), "quantity", 1, "restock", true),
                Map.of("item", "WATER", "original_line", original.rows("lines").get(1).id(), "quantity", 2)));
        sold("sale-unstocked", r);
        Document cost = cost("sale-unstocked", r);
        assertEquals("Incomplete", cost.getString("stock_check"));
        assertEquals(List.of("JUICE NotStocked 1 BOTTLE"), gaps(cost));
        assertEquals(List.of("WATER 2 8667 152"), rows(cost));
        assertEquals("100 433333", inStock("sale-unstocked", "WATER", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-reval/store-manager")
    void aReturnIntoAShortageWritesDownTheRevaluation() {
        cafe("sale-reval");
        String shift = shift("sale-reval", "K1", AN);
        Map<String, Balance> before = balances("sale-reval", "W1");
        Document original = sold("sale-reval", sale("sale-reval", shift, "WATER 90 10000"));   // at 4333 and a third
        TenantContext.run("sale-reval", () -> stock.post("Test", "DEARER", clock.today(), List.of(received("WATER", "W1", "10", "BOTTLE", "9000"))));
        sold("sale-reval", sale("sale-reval", shift, "WATER 40 10000"));   // 20 short, taken at 9000
        assertEquals("-20 -180000", inStock("sale-reval", "WATER", "W1"));
        Balance dearer = TenantContext.call("sale-reval", () -> stock.balance("WATER", "W1"));
        Map<String, Object> r = giveBack("sale-reval", shift, original, 0, 45, 450_000, null);
        sold("sale-reval", r);
        // 20 of the 45 settle the shortage, and cost 86667 instead of 180000
        assertEquals(List.of("WATER 45 195000 152", "revaluation WATER 0 93333 152"), rows(cost("sale-reval", r)));
        Balance after = TenantContext.call("sale-reval", () -> stock.balance("WATER", "W1"));
        BigDecimal written = cost("sale-reval", r).rows("rows").stream().map(x -> new BigDecimal(x.getString("value"))).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(plain(after.value().subtract(dearer.value())), plain(written));
        assertEquals(before.keySet(), balances("sale-reval", "W1").keySet());
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-norefund/cashier")
    void aCashierCannotTakeGoodsBack() {
        cafe("sale-norefund");
        String shift = shift("sale-norefund", "K1", AN);
        Document original = sold("sale-norefund", sale("sale-norefund", shift, "WATER 1 10000"));
        Map<String, Object> r = giveBack("sale-norefund", shift, original, 0, 1, 10_000, null);
        send("sale-norefund", r).then().statusCode(403).body("code", equalTo("pos.return.not-allowed"));
        in("sale-norefund").body(text(r)).post("/api/doc/PosSale").then().statusCode(403);   // nor write a draft
        mcp("sale-norefund", "create_document", "{\"doctype\":\"PosSale\",\"data\":" + text(r) + "}").body("result.isError", equalTo(true))
                .body("result.structuredContent.code", equalTo("pos.return.not-allowed"));
        // One that somebody else drafted is not theirs to see, and submitting it is refused in the hook as well
        in("sale-norefund").post("/api/doc/PosSale/" + original.name() + "/cancel").then().statusCode(403);
        assertEquals("99 429000", inStock("sale-norefund", "WATER", "W1"));
    }

    // --- Who sees what ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-own/cashier")
    void aCashierReadsTheirOwnSalesAndNoCosts() {
        cafe("sale-own");
        String own = shift("sale-own", "K1", AN);
        String theirs = shift("sale-own", "K2", BINH);
        Map<String, Object> mine = sale("sale-own", own, "LATTE 1 45000");
        sold("sale-own", mine);
        Map<String, Object> other = sale("sale-own", theirs, "LATTE 1 45000");
        TenantContext.run("sale-own", () -> store.submit("PosSale", store.insert("PosSale", other, BINH).name()));
        in("sale-own").get("/api/doc/PosSale").then().statusCode(200).body("name", contains(mine.get("receipt_id")));
        in("sale-own").get("/api/doc/PosSale/" + other.get("receipt_id")).then().statusCode(404);
        in("sale-own").get("/api/doc/PosShift").then().statusCode(200).body("name", contains(own));
        in("sale-own").get("/api/doc/PosShift/" + theirs).then().statusCode(404);
        in("sale-own").get("/api/doc/PosSaleCost").then().statusCode(403);
        in("sale-own").get("/api/doc/PosSaleCost/" + mine.get("receipt_number")).then().statusCode(403);
        in("sale-own").body("{}").post("/api/doc/PosSaleCost").then().statusCode(403);
        in("sale-own").get("/api/stock/balances").then().statusCode(403);

        mcp("sale-own", "search_documents", "{\"doctype\":\"PosSale\"}").body("result.structuredContent.items", hasSize(1));
        mcp("sale-own", "get_document", "{\"doctype\":\"PosSale\",\"name\":\"" + other.get("receipt_id") + "\"}").body("result.isError", equalTo(true));
        for (String call : List.of("search_documents {\"doctype\":\"PosSaleCost\"}", "get_document {\"doctype\":\"PosSaleCost\",\"name\":\"" + mine.get("receipt_number") + "\"}")) {
            mcp("sale-own", call.split(" ")[0], call.split(" ")[1]).body("result.isError", equalTo(true)).body("result.structuredContent.code", equalTo("permission.read"));
        }
        mcp("sale-own", "list_doctypes", "{}").body("result.structuredContent.items.name", hasItem("PosSale")).body("result.structuredContent.items.name", not(hasItem("PosSaleCost")));
    }

    @Test
    @TestSecurity(user = "u-books", roles = "/tenants/sale-books/accountant")
    void anAccountantReadsEverythingAndWritesNothing() {
        cafe("sale-books");
        String shift = shift("sale-books", "K1", AN);
        Map<String, Object> sale = sale("sale-books", shift, "LATTE 1 45000");
        TenantContext.run("sale-books", () -> store.submit("PosSale", store.insert("PosSale", sale, AN).name()));
        for (String doctype : List.of("PosRegister", "PosShift", "PosSale", "PosSaleCost")) {
            in("sale-books").get("/api/doc/" + doctype).then().statusCode(200).body("size()", equalTo(doctype.equals("PosRegister") ? 3 : 1));
            in("sale-books").body("{}").post("/api/doc/" + doctype).then().statusCode(403);
        }
        in("sale-books").queryParam("stock_check", "Refused").get("/api/doc/PosSaleCost").then().statusCode(200).body("size()", equalTo(0));
    }

    @Test
    @TestSecurity(user = "u-bot", roles = "/tenants/sale-bot/release-bot")
    void theReleaseBotWritesNothing() {
        cafe("sale-bot");
        for (String doctype : List.of("PosRegister", "PosShift", "PosSale", "PosSaleCost")) {
            in("sale-bot").body("{}").post("/api/doc/" + doctype).then().statusCode(403);
            mcp("sale-bot", "create_document", "{\"doctype\":\"" + doctype + "\",\"data\":{}}").body("result.isError", equalTo(true))
                    .body("result.structuredContent.code", equalTo("permission.create"));
        }
    }

    @Test
    @TestSecurity(user = AN, roles = {"/tenants/sale-ta/store-manager", "/tenants/sale-tb/store-manager"})
    void anotherTenantSeesNothing() {
        cafe("sale-ta");
        cafe("sale-tb");
        String shiftA = shift("sale-ta", "K1", AN);
        Map<String, Object> sale = sale("sale-ta", shiftA, "WATER 1 10000");
        Document original = sold("sale-ta", sale);
        for (String doctype : List.of("PosShift", "PosSale", "PosSaleCost")) in("sale-tb").get("/api/doc/" + doctype).then().statusCode(200).body("size()", equalTo(0));
        in("sale-tb").get("/api/doc/PosSale/" + original.name()).then().statusCode(404);
        in("sale-tb").get("/api/doc/PosSaleCost/" + sale.get("receipt_number")).then().statusCode(404);
        int rows = TenantContext.call("sale-tb", () -> tx.inTenantTx(conn -> {
            try (var rs = conn.createStatement().executeQuery("SELECT count(*) FROM astra_doc WHERE doctype IN ('PosShift', 'PosSale', 'PosSaleCost')")) {
                rs.next();
                return rs.getInt(1);
            }
        }));
        assertEquals(0, rows);
        String shiftB = shift("sale-tb", "K1", AN);   // the same register, number and receipt are free there
        refused("sale-tb", giveBack("sale-tb", shiftB, original, 0, 1, 10_000, null), "pos.return.not-a-sale original");
        sale.put("shift", shiftB);
        sold("sale-tb", sale);
        assertEquals("99 429000", inStock("sale-ta", "WATER", "W1"));
        assertEquals("99 429000", inStock("sale-tb", "WATER", "W1"));
    }

    // --- Many at once ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-two/cashier")
    void twoRegistersSellTheSameItemsAtOnce() throws Exception {
        cafe("sale-two");
        Map<String, Balance> before = balances("sale-two", "W1");
        String one = shift("sale-two", "K1", AN);
        String two = shift("sale-two", "K2", AN);
        List<Callable<Integer>> work = new ArrayList<>();
        for (int i = 0; i < 15; i++) {   // the same items, listed in opposite orders
            Map<String, Object> a = sale("sale-two", one, "WATER 1 10000", "LATTE 1 45000");
            Map<String, Object> b = sale("sale-two", two, "LATTE 1 45000", "WATER 1 10000");
            work.add(() -> send("sale-two", a).statusCode());
            work.add(() -> send("sale-two", b).statusCode());
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            for (Future<Integer> f : pool.invokeAll(work)) assertEquals(201, f.get());
        }
        assertTrue(inStock("sale-two", "WATER", "W1").startsWith("70 "));
        assertTrue(inStock("sale-two", "MILK", "W1").startsWith("94 "));
        assertCostsEqualStock("sale-two", "W1", "152", before);
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-account/cashier")
    void aSaleWaitsForAChangeOfItsInventoryAccount() throws Exception {
        cafe("sale-account");
        TenantContext.run("sale-account", () -> {
            store.insert("Warehouse", Map.of("code", "W3", "title", "Holds nothing, so its account can still change"), "fixture");
            register("K4", "S1", "W3");
        });
        String shift = shift("sale-account", "K4", AN);
        Map<String, Object> sale = sale("sale-account", shift, "WATER 1 10000");
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> accountant = pool.submit(() -> TenantContext.run("sale-account", () -> tx.inTenantTx(conn -> {
                store.update("InventoryAccounts", "inventory-accounts", Map.of("warehouses",
                        List.of(Map.of("warehouse", "W2", "inventory_account", "156"), Map.of("warehouse", "W3", "inventory_account", "156"))));
                changed.countDown();
                assertTrue(commit.await(30, TimeUnit.SECONDS));
                return null;
            })));
            try {
                assertTrue(changed.await(30, TimeUnit.SECONDS));
                Future<Response> waiting = pool.submit(() -> send("sale-account", sale));
                assertThrows(TimeoutException.class, () -> waiting.get(1, TimeUnit.SECONDS));
                commit.countDown();
                accountant.get(30, TimeUnit.SECONDS);
                waiting.get(30, TimeUnit.SECONDS).then().statusCode(201);
            } finally {
                commit.countDown();
            }
        }
        assertEquals(List.of("WATER -1 0 156"), rows(cost("sale-account", sale)));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-close/cashier")
    void aShiftThatClosesWaitsForItsSalesAndRefusesTheNext() throws Exception {
        cafe("sale-close");
        String shift = shift("sale-close", "K1", AN);
        AtomicInteger accepted = new AtomicInteger();
        CountDownLatch some = new CountDownLatch(10);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<Response>> refusals = IntStream.range(0, 2).mapToObj(t -> pool.submit(() -> {
                for (int i = 0; i < 1000; i++) {
                    Response r = send("sale-close", sale("sale-close", shift, "WATER 1 10000"));
                    if (r.statusCode() != 201) return r;
                    accepted.incrementAndGet();
                    some.countDown();
                }
                throw new AssertionError("the shift never closed");
            })).toList();
            assertTrue(some.await(60, TimeUnit.SECONDS));
            int counted = TenantContext.call("sale-close", () -> tx.inTenantTx(conn -> {   // in the order that closing has to take
                store.lock("InventoryAccounts", "inventory-accounts", LockMode.SHARED);
                store.takeTurn("PosShift", shift, LockMode.EXCLUSIVE);   // before the row, as every sale does
                store.lock("PosShift", shift, LockMode.EXCLUSIVE);   // so that no sale follows the count
                close(shift);
                int found = store.find("PosSale", Map.of("shift", shift, "docstatus", "1"), 5000).size();
                Thread.sleep(300);   // sales that arrive now have to wait
                return found;
            }));
            for (Future<Response> f : refusals) f.get(60, TimeUnit.SECONDS).then().statusCode(422).body("details.code", contains("pos.shift.closed"));
            assertEquals(accepted.get(), counted);
            assertEquals(100 - counted + "", inStock("sale-close", "WATER", "W1").split(" ")[0]);
        }
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-mix/store-manager")
    void salesReturnsStockDocumentsAndSettingsAtOnceNeverDeadlock() throws Exception {
        cafe("sale-mix");
        String shift = shift("sale-mix", "K1", AN);
        List<Document> originals = IntStream.range(0, 10).mapToObj(i -> sold("sale-mix", sale("sale-mix", shift, "WATER 2 10000", "LATTE 2 45000"))).toList();
        List<Callable<String>> work = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Map<String, Object> s = sale("sale-mix", shift, "LATTE 1 45000", "WATER 1 10000");
            work.add(() -> String.valueOf(send("sale-mix", s).statusCode()));
            Map<String, Object> r = giveBack("sale-mix", shift, originals.get(i % 10), i < 10 ? 0 : 1, 1, i < 10 ? 10_000 : 45_000, true);
            work.add(() -> String.valueOf(send("sale-mix", r).statusCode()));
            int n = i;
            work.add(() -> TenantContext.call("sale-mix", () -> {
                Map<String, Object> entry = Map.of("purpose", n % 2 == 0 ? "Receipt" : "Issue", "warehouse", "W1", "items", List.of(
                        n % 2 == 0 ? Map.of("item", "WATER", "qty", 3, "unit", "BOTTLE", "unit_cost", 5000 + n) : Map.of("item", "WATER", "qty", 1, "unit", "BOTTLE"),
                        n % 2 == 0 ? Map.of("item", "MILK", "qty", 1, "unit", "L", "unit_cost", 31_000) : Map.of("item", "MILK", "qty", 1, "unit", "L")));
                store.submit("StockEntry", store.insert("StockEntry", entry, "fixture").name());
                return "201";
            }));
            if (i % 5 == 0) work.add(() -> TenantContext.call("sale-mix", () -> {
                for (int attempt = 0; ; attempt++) {
                    try {
                        store.update("InventoryAccounts", "inventory-accounts", Map.of("issue_expense", n % 2 == 0 ? "642" : "632"));
                        return "201";
                    } catch (DocValidationException e) {   // somebody else saved it in between
                        if (attempt == 5) throw e;
                    }
                }
            }));
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(12)) {
            for (Future<String> f : pool.invokeAll(work)) assertEquals("201", f.get());
        }
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-agree/store-manager")
    void stockAndCostsAgreeAfterAMixOfSalesAndReturns() {
        cafe("sale-agree");
        Map<String, Map<String, Balance>> before = Map.of("W1", balances("sale-agree", "W1"), "W2", balances("sale-agree", "W2"));
        String one = shift("sale-agree", "K1", AN);
        String two = shift("sale-agree", "K3", AN);
        Random random = new Random(42);
        Map<Document, int[]> left = new LinkedHashMap<>();   // pieces not given back yet
        Map<Document, long[]> paid = new LinkedHashMap<>();
        for (int i = 0; i < 60; i++) {
            String shift = random.nextBoolean() ? one : two;
            Document original = left.keySet().stream().skip(left.isEmpty() ? 0 : random.nextInt(left.size())).findFirst().orElse(null);
            int index = random.nextInt(2);
            if (original == null || random.nextInt(3) > 0 || left.get(original)[index] == 0) {
                int lattes = 1 + random.nextInt(7);
                int waters = 1 + random.nextInt(20);
                Map<String, Object> s = sale("sale-agree", shift, "LATTE " + lattes + " 45000 " + (random.nextBoolean() ? "SIZE:M,EXTRA:SHOT" : "SUGAR:NONE"), "WATER " + waters + " 10001");
                Document sold = sold("sale-agree", s);
                left.put(sold, new int[] {lattes, waters});
                paid.put(sold, new long[2]);
                continue;
            }
            int quantity = 1 + random.nextInt(left.get(original)[index]);
            Map<String, Object> r = giveBack("sale-agree", shift, original, index, quantity, quantity * (index == 0 ? 45_000L : 10_001L), random.nextInt(4) == 0 ? null : (Boolean) true);
            sold("sale-agree", r);
            left.get(original)[index] -= quantity;
        }
        assertCostsEqualStock("sale-agree", "W1", "152", before.get("W1"));
        assertCostsEqualStock("sale-agree", "W2", "156", before.get("W2"));

        // Everything given back at once, all of it restocked: the original's cost is reversed exactly
        Document whole = sold("sale-agree", sale("sale-agree", one, "LATTE 7 45000"));
        Map<String, BigDecimal> net = new TreeMap<>();
        for (int quantity : new int[] {2, 4, 1}) {
            Map<String, Object> r = giveBack("sale-agree", one, whole, 0, quantity, quantity * 45_000L, true);
            sold("sale-agree", r);
            sum(cost("sale-agree", r), net);
        }
        sum(cost("sale-agree", Map.of("receipt_number", whole.getString("receipt_number"))), net);
        net.forEach((key, amount) -> assertEquals(0, amount.signum(), key + " " + amount));
    }

    private static void sum(Document cost, Map<String, BigDecimal> into) {
        for (Document.Row row : cost.rows("rows")) {
            if (!row.getString("kind").equals("Movement")) continue;
            into.merge(row.getString("item") + " quantity", new BigDecimal(row.getString("quantity")), BigDecimal::add);
            into.merge(row.getString("item") + " value", new BigDecimal(row.getString("value")), BigDecimal::add);
        }
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/sale-speed/cashier")
    void aSaleOfTenLinesIsQuick() {
        cafe("sale-speed");
        String shift = shift("sale-speed", "K1", AN);
        String[] lines = IntStream.range(0, 10).mapToObj(i -> i % 2 == 0 ? "LATTE 1 55000 SIZE:L" : "WATER 1 10000").toArray(String[]::new);
        List<Long> micros = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            Map<String, Object> sale = sale("sale-speed", shift, lines);
            long start = System.nanoTime();
            send("sale-speed", sale).then().statusCode(201);
            if (i >= 20) micros.add((System.nanoTime() - start) / 1000);
        }
        micros.sort(null);
        System.out.printf("PosSale of 10 lines, created and submitted over HTTP: median %.1f ms, 95th percentile %.1f ms%n", micros.get(50) / 1000.0, micros.get(95) / 1000.0);
        assertTrue(micros.get(50) < 1_000_000, "median " + micros.get(50) + " µs");
    }
}
