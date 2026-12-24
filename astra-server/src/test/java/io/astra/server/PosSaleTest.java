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
            Map.of("152", "Asset", "156", "Asset", "1111", "Asset", "1381", "Asset", "3381", "Liability", "632", "Expense", "642", "Expense")
                    .forEach((number, type) -> store.insert("Account", Map.of("account_number", number, "account_name", number, "root_type", type), "fixture"));
            for (String n : List.of("1", "2")) {
                store.insert("Warehouse", Map.of("code", "W" + n, "title", "Warehouse " + n), "fixture");
                store.insert("Store", Map.of("code", "S" + n, "title", "Store " + n, "address", "x"), "fixture");
            }
            store.insert("InventoryAccounts", Map.of("inventory_account", "152", "cost_of_goods_sold", "632", "receipt_counterpart", "1111", "issue_expense", "642",
                    "count_shortage", "1381", "count_surplus", "3381", "warehouses", List.of(Map.of("warehouse", "W2", "inventory_account", "156"))), "fixture");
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

    /**
     * What closing will leave behind: the shift held alone, and then submitted. Nothing in the app can do that yet, and
     * the kernel's own submit asks the app.
     */
    private void close(String shift) {
        store.lock("PosShift", shift, LockMode.EXCLUSIVE);
        tx.inTenantTx(conn -> {
            try (var ps = conn.prepareStatement("UPDATE astra_doc SET docstatus = 1 WHERE doctype = 'PosShift' AND name = ?")) {
                ps.setString(1, shift);
                assertEquals(1, ps.executeUpdate());
            }
            return null;
        });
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
    @TestSecurity(user = AN, roles = "/tenants/pos-register/store-manager")
    void aRegisterSellsForOneStoreAndKeepsItsPrefix() {
        cafe("pos-register");
        TenantContext.run("pos-register", () -> {
            store.insert("Warehouse", Map.of("code", "W9", "title", "Of store 2", "store", "S2"), "fixture");
            store.insert("Warehouse", Map.of("code", "W8", "title", "Closed", "active", false), "fixture");
        });
        String url = "/api/doc/PosRegister";
        Map<String, Object> good = new HashMap<>(Map.of("receipt_prefix", "K9", "title", "x", "store", "S1", "warehouse", "W1"));
        for (String[] c : new String[][] {{"receipt_prefix", "k-1", "pos.register.prefix-invalid"}, {"warehouse", "W9", "pos.register.warehouse-of-another"},
                {"warehouse", "W8", "pos.register.warehouse-inactive"}, {"receipt_prefix", "K1", "doc.already-exists"}}) {
            Map<String, Object> bad = new HashMap<>(good);
            bad.put(c[0], c[1]);
            in("pos-register").body(text(bad)).post(url).then().statusCode(422).body("details.code", contains(c[2]));
        }
        Map<String, Object> noMethod = new HashMap<>(good);
        noMethod.put("takes_cash", false);
        in("pos-register").body(text(noMethod)).post(url).then().statusCode(422).body("details.code", contains("pos.register.no-payment-method"));
        in("pos-register").body(text(good)).post(url).then().statusCode(201).body("name", equalTo("K9")).body("data.takes_vietqr", equalTo(false));
        in("pos-register").body("{\"receipt_prefix\":\"K10\"}").put(url + "/K9").then().statusCode(422).body("details.code", contains("pos.register.prefix-fixed"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-open/cashier")
    void aCashierOpensAShiftOnTheBoundDevice() {
        cafe("pos-open");
        String url = "/api/doc/PosShift";
        Map<String, Object> other = new HashMap<>(opening("K1"));
        other.put("device", "phone");
        in("pos-open").body(text(other)).post(url).then().statusCode(422).body("details.code", contains("pos.shift.device-other"));
        Map<String, Object> negative = new HashMap<>(opening("K1"));
        negative.put("opening_cash", -1);
        in("pos-open").body(text(negative)).post(url).then().statusCode(422).body("details.code", contains("pos.shift.opening-cash-negative"));
        TenantContext.run("pos-open", () -> store.update("PosRegister", "K2", Map.of("active", false, "device", "")));
        in("pos-open").body(text(opening("K2"))).post(url).then().statusCode(422).body("details.code", contains("pos.shift.register-inactive", "pos.shift.device-other"));

        String today = TenantContext.call("pos-open", () -> clock.today()).toString();
        String name = in("pos-open").body(text(opening("K1"))).post(url).then().statusCode(201).body("docstatus", equalTo(0)).body("data.cashier", equalTo(AN))
                .body("data.business_date", equalTo(today)).body("data.store", equalTo("S1")).body("data.warehouse", equalTo("W1"))
                .body("data.takes_vietqr", equalTo(true)).body("data.opened_at", notNullValue()).extract().path("name");
        in("pos-open").body(text(opening("K1"))).post(url).then().statusCode(422).body("details.code", contains("pos.shift.already-open"));
        // Closing would be final, and nothing counts the cash or posts the shift yet
        in("pos-open").post(url + "/" + name + "/submit").then().statusCode(422).body("details.code", contains("pos.shift.closing-unavailable"));
        in("pos-open").body("{\"opening_cash\":1}").put(url + "/" + name).then().statusCode(403);
        in("pos-open").post(url + "/" + name + "/cancel").then().statusCode(403);
        TenantContext.run("pos-open", () -> {
            assertEquals(0, store.get("PosShift", name).orElseThrow().docstatus());
            assertEquals("pos.shift.opening-fixed", assertThrows(DocValidationException.class,
                    () -> store.update("PosShift", name, Map.of("register", "K3"))).messages().getFirst().code());
            assertEquals("1", plain(store.update("PosShift", name, Map.of("opening_cash", 1)).orElseThrow().get("opening_cash")));   // a manager corrects it
            tx.inTenantTx(conn -> { close(name); return null; });
        });
        in("pos-open").body(text(opening("K1"))).post(url).then().statusCode(201);   // the register is free again
    }

    @Test
    void aShiftNeedsTheAccountsForStock() {
        TenantContext.run("pos-noaccounts", () -> {
            store.insert("Warehouse", Map.of("code", "W1", "title", "x"), "fixture");
            store.insert("Store", Map.of("code", "S1", "title", "x", "address", "x"), "fixture");
            register("K1", "S1", "W1");
            assertEquals("pos.shift.accounts-missing", assertThrows(DocValidationException.class,
                    () -> store.insert("PosShift", opening("K1"), AN)).messages().getFirst().code());
        });
    }

    @Test
    void theBusinessDateIsTheDayInTheTenantsZone() {
        cafe("pos-zone");
        TenantContext.run("pos-zone", () -> {
            store.insert("TenantSettings", Map.of("time_zone", "Pacific/Kiritimati"), "fixture");   // 14 hours ahead of UTC
            Document shift = store.insert("PosShift", opening("K1"), AN);
            assertEquals(LocalDate.now(ZoneId.of("Pacific/Kiritimati")).toString(), shift.getString("business_date"));
            assertTrue(shift.getString("opened_at").endsWith("+14:00"));
        });
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-open2/cashier")
    @SuppressWarnings("unchecked")
    void ofShiftsOpenedAtOnceOneOpens() throws Exception {
        cafe("pos-open2");
        List<Integer> answers = this.<Integer>atOnce(8, () -> in("pos-open2").body(text(opening("K1"))).post("/api/doc/PosShift").statusCode());
        assertEquals(1, answers.stream().filter(s -> s == 201).count(), answers.toString());
        assertEquals(7, answers.stream().filter(s -> s == 422).count(), answers.toString());
    }

    // --- Sales ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-sale/cashier")
    void aSaleTakesItsIngredientsFromStockAndTellsTheCashierNothingAboutThem() {
        cafe("pos-sale");
        String shift = shift("pos-sale", "K1", AN);
        Map<String, Object> sale = sale("pos-sale", shift, "LATTE 2 55000 SIZE:L,SUGAR:NONE", "WATER 1 10000");
        sale.put("payments", List.of(new HashMap<>(Map.of("method", "Cash", "amount", 100_000, "tendered", 200_000)),
                Map.of("method", "VietQR", "amount", 20_000, "confirmed", true)));
        Response answer = send("pos-sale", sale);
        answer.then().statusCode(201).body("name", equalTo(sale.get("receipt_id"))).body("docstatus", equalTo(1)).body("owner", equalTo(AN))
                .body("data.price_check", equalTo("OK")).body("data.book_total", equalTo(120_000)).body("data.tax", equalTo(8148 + 741))
                .body("data.register", equalTo("K1")).body("data.store", equalTo("S1")).body("data.time_differs", equalTo(false))
                .body("data.payments[0].change", equalTo(100_000)).body("data.payments[0].confirmed_by", nullValue())
                .body("data.payments[1].confirmed_by", equalTo(AN)).body("data.payments[1].change", nullValue());
        for (String secret : List.of("MILK", "COFFEE", "SUGAR\"", "152", "stock", "cost", "PosSaleCost")) assertFalse(answer.asString().contains(secret), secret + " in " + answer.asString());

        Document cost = cost("pos-sale", sale);
        // 0.054 kg of coffee at 250000, 0.6 l of milk at 30000, a bottle out of 100 worth 433333
        assertEquals(List.of("COFFEE -0.054 -13500 152", "MILK -0.6 -18000 152", "WATER -1 -4333 152"), rows(cost));
        assertEquals("Complete", cost.getString("stock_check"));
        assertEquals(List.of(), gaps(cost));
        assertEquals("99.4 2982000", inStock("pos-sale", "MILK", "W1"));
        List<String> lines = saved("pos-sale", sale).rows("lines").stream().map(Document.Row::id).toList();
        assertEquals(List.of(lines.get(0), lines.get(0), lines.get(1)), cost.rows("rows").stream().map(r -> r.getString("line")).toList());
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-bad/cashier")
    void aMalformedSaleIsRefused() {
        cafe("pos-bad");
        String shift = shift("pos-bad", "K1", AN);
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
        cases.put(s -> s.put("receipt_id", UUID.randomUUID().toString()), "pos.sale.receipt-id-invalid receipt_id");
        cases.put(s -> s.put("receipt_id", uuidV7().toUpperCase()), "pos.sale.receipt-id-invalid receipt_id");
        cases.put(s -> s.put("receipt_number", ((String) s.get("receipt_number")).replace("K1", "K2")), "pos.sale.receipt-number-invalid receipt_number");
        cases.put(s -> s.put("receipt_number", ((String) s.get("receipt_number")).replaceFirst("-\\d+$", "-7")), "pos.sale.receipt-number-invalid receipt_number");
        cases.put(s -> s.put("received_at", "2026-01-01T00:00:00Z"), "doctype.field.read-only received_at");
        cases.forEach((change, expected) -> {
            Map<String, Object> sale = sale("pos-bad", shift, "LATTE 2 50000");
            change.accept(sale);
            refused("pos-bad", sale, expected);
        });
        TenantContext.run("pos-bad", () -> {
            assertEquals(List.of(), store.find("PosSale", Map.of(), 10));
            assertEquals(List.of(), store.find("PosSaleCost", Map.of(), 10));
        });
        assertEquals("100 3000000", inStock("pos-bad", "MILK", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-method/cashier")
    void aShiftTakesThePaymentsItsRegisterTookWhenItOpened() {
        cafe("pos-method");
        TenantContext.run("pos-method", () -> store.update("PosRegister", "K1", Map.of("takes_vietqr", false)));
        String shift = shift("pos-method", "K1", AN);
        TenantContext.run("pos-method", () -> store.update("PosRegister", "K1", Map.of("takes_vietqr", true, "warehouse", "W2")));
        Map<String, Object> sale = sale("pos-method", shift, "WATER 1 10000");
        sale.put("payments", List.of(Map.of("method", "VietQR", "amount", 10_000, "confirmed", true)));
        refused("pos-method", sale, "pos.payment.method-not-taken payments[0].method");
        sold("pos-method", sale("pos-method", shift, "WATER 1 10000"));
        assertEquals("99 429000", inStock("pos-method", "WATER", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-shifts/cashier")
    void aCashierSellsOnlyInTheirOwnOpenShift() {
        cafe("pos-shifts");
        String theirs = shift("pos-shifts", "K2", BINH);
        String own = shift("pos-shifts", "K1", AN);
        refused("pos-shifts", sale("pos-shifts", theirs, "WATER 1 10000"), "pos.sale.not-your-shift shift");
        Map<String, Object> nowhere = sale("pos-shifts", own, "WATER 1 10000");
        nowhere.put("shift", "SHF-NONE");
        refused("pos-shifts", nowhere, "pos.sale.not-your-shift shift");   // the same answer: it does not tell which shifts exist
        TenantContext.run("pos-shifts", () -> tx.inTenantTx(conn -> { close(own); return null; }));
        refused("pos-shifts", sale("pos-shifts", own, "WATER 1 10000"), "pos.shift.closed shift");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-price/cashier")
    void aSaleIsPricedAgainAndNeverRefusedForItsPrice() {
        cafe("pos-price");
        String shift = shift("pos-price", "K1", AN);
        Map<String, Object> tampered = sale("pos-price", shift, "LATTE 1 1000");
        send("pos-price", tampered).then().statusCode(201).body("data.price_check", equalTo("Mismatch")).body("data.total", equalTo(1000)).body("data.book_total", equalTo(45_000));

        Map<String, Object> promoted = sale("pos-price", shift, "LATTE 1 45000");
        promoted.put("price_book", "fake-2");
        send("pos-price", promoted).then().statusCode(201).body("data.price_check", equalTo("Mismatch")).body("data.book_total", equalTo(40_500));
        Map<String, Object> right = sale("pos-price", shift, "LATTE 1 45000");
        right.put("price_book", "fake-2");
        right.put("lines", List.of(Map.of("item", "LATTE", "quantity", 1, "unit_price", 45_000, "discount", 4_500, "net", 40_500, "promotion", "PROMO-1", "tax_rate", 8, "tax", 3_000)));
        right.put("total", 40_500);
        right.put("payments", List.of(cash(40_500)));
        send("pos-price", right).then().statusCode(201).body("data.price_check", equalTo("OK")).body("data.discount", equalTo(4_500));

        Map<String, Object> wrongTax = sale("pos-price", shift, "LATTE 1 45000");   // the total is right and the VAT in it is not
        wrongTax.put("lines", List.of(Map.of("item", "LATTE", "quantity", 1, "unit_price", 45_000, "net", 45_000, "tax_rate", 10, "tax", 4_091)));
        send("pos-price", wrongTax).then().statusCode(201).body("data.price_check", equalTo("Mismatch")).body("data.book_total", equalTo(45_000));

        for (String version : new String[] {"gone", null}) {
            Map<String, Object> unknown = sale("pos-price", shift, "LATTE 1 45000");
            unknown.put("price_book", version);
            send("pos-price", unknown).then().statusCode(201).body("data.price_check", equalTo("UnknownBook")).body("data.book_total", nullValue());
            assertEquals("Complete", cost("pos-price", unknown).getString("stock_check"));
        }
        Map<String, Object> options = sale("pos-price", shift, "LATTE 1 45000 PEARLS:YES");
        send("pos-price", options).then().statusCode(201).body("data.price_check", equalTo("NotPriceable")).body("data.book_total", nullValue());
        assertEquals(List.of("LATTE OptionsUnknown"), gaps(cost("pos-price", options)));
        assertEquals(3, rows(cost("pos-price", options)).size());   // the plain drink is taken all the same
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-time/cashier")
    void bothTimesAreKeptAndAGapBetweenThemIsFlagged() {
        cafe("pos-time");
        TenantContext.run("pos-time", () -> store.insert("TenantSettings", Map.of("time_zone", "Asia/Ho_Chi_Minh"), "fixture"));
        String shift = shift("pos-time", "K1", AN);
        for (int minutes : new int[] {-11, -9, 9, 11}) {
            OffsetDateTime at = OffsetDateTime.now(ZoneId.of("UTC")).plusMinutes(minutes);
            Map<String, Object> sale = sale("pos-time", shift, "WATER 1 10000");
            sale.put("device_time", at.toString());
            send("pos-time", sale).then().statusCode(201).body("data.time_differs", equalTo(Math.abs(minutes) > 10));
            Document saved = saved("pos-time", sale);
            assertEquals(at.toInstant(), OffsetDateTime.parse(saved.getString("device_time")).toInstant());
            assertTrue(Duration.between(OffsetDateTime.parse(saved.getString("received_at")), OffsetDateTime.now()).abs().toSeconds() < 60);
            assertEquals(at.atZoneSameInstant(ZoneId.of("Asia/Ho_Chi_Minh")).toLocalDateTime(), FakePriceBooks.PRICED_AT.get("S1"));   // promotions run by the shop's clock
        }
        Map<String, Object> long_ago = sale("pos-time", shift, "WATER 1 10000");
        long_ago.put("device_time", "1970-01-01T00:00:00Z");   // a device that lost its clock still sells
        send("pos-time", long_ago).then().statusCode(201).body("data.time_differs", equalTo(true));
    }

    // --- Stock that cannot be taken ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-gaps/cashier")
    void whatHasNoRecipeIsSoldAndWrittenDownForTheManager() {
        cafe("pos-gaps");
        String shift = shift("pos-gaps", "K1", AN);
        Map<String, Object> sale = sale("pos-gaps", shift, "TEA 1 20000", "WATER 1 10000");
        assertFalse(send("pos-gaps", sale).then().statusCode(201).extract().asString().contains("NoRecipe"));
        Document cost = cost("pos-gaps", sale);
        assertEquals("Incomplete", cost.getString("stock_check"));
        assertEquals(List.of("TEA NoRecipe"), gaps(cost));
        assertEquals(List.of("WATER -1 -4333 152"), rows(cost));
        for (int i = 0; i < 5; i++) sold("pos-gaps", sale("pos-gaps", shift, "WATER 50 10000"));   // more than there is
        assertTrue(inStock("pos-gaps", "WATER", "W1").startsWith("-151 -"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-refused/cashier")
    void aSaleTheLedgerWillNeverTakeIsKeptAndFlagged() {
        cafe("pos-refused");
        String shift = shift("pos-refused", "K1", AN);
        TenantContext.run("pos-refused", () -> store.update("Warehouse", "W1", Map.of("active", false)));
        Map<String, Object> sale = sale("pos-refused", shift, "LATTE 1 45000");
        String answer = send("pos-refused", sale).then().statusCode(201).body("docstatus", equalTo(1)).body("data.price_check", equalTo("OK")).extract().asString();
        for (String secret : List.of("MILK", "W1", "warehouse", "efused\"")) assertFalse(answer.contains(secret), answer);
        Document cost = cost("pos-refused", sale);
        assertEquals("Refused", cost.getString("stock_check"));
        assertTrue(cost.getString("refusal").contains("W1"));
        assertEquals(List.of("COFFEE Refused 0.018 KG", "MILK Refused 0.2 L", "SUGAR Refused 0.01 KG"), gaps(cost));
        assertEquals(List.of(), rows(cost));
        assertEquals("100 3000000", inStock("pos-refused", "MILK", "W1"));

        // A balance the ledger cannot keep is found after its locks are taken
        TenantContext.run("pos-refused", () -> {
            store.update("Warehouse", "W1", Map.of("active", true));
            item("ICE", "BOTTLE", true, 1, null);
            stock.post("Test", "HUGE", clock.today(), List.of(Movement.issued("1", "ICE", "W1", new BigDecimal("999999990000"), "BOTTLE")));
        });
        Map<String, Object> much = sale("pos-refused", shift, "ICE 10000 1", "LATTE 1 45000");
        send("pos-refused", much).then().statusCode(201);
        assertEquals("Refused", cost("pos-refused", much).getString("stock_check"));
        assertEquals("100 3000000", inStock("pos-refused", "MILK", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-retry/cashier")
    void aSaleThatMeetsAChangingItemIsSentAgain() throws Exception {
        cafe("pos-retry");
        String shift = shift("pos-retry", "K1", AN);
        TenantContext.run("pos-retry", () -> {
            item("CREAM", "L", true, 0, "ML");   // has never moved, so its unit can still change
            String name = store.insert("Recipe", Map.of("item", "TEA", "ingredients", List.of(Map.of("item", "CREAM", "quantity", 1, "unit", "L"))), "fixture").name();
            store.submit("Recipe", name);
        });
        Map<String, Object> sale = sale("pos-retry", shift, "TEA 1 20000");
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> manager = pool.submit(() -> TenantContext.run("pos-retry", () -> tx.inTenantTx(conn -> {
                store.update("Item", "CREAM", Map.of("stock_unit", "ML", "units", List.of(Map.of("unit", "L", "factor", 1000))));
                changed.countDown();
                assertTrue(commit.await(30, TimeUnit.SECONDS));
                return null;
            })));
            assertTrue(changed.await(30, TimeUnit.SECONDS));
            Future<Response> waiting = pool.submit(() -> send("pos-retry", sale));
            assertThrows(TimeoutException.class, () -> waiting.get(1, TimeUnit.SECONDS));   // has read the recipe and waits for the item
            commit.countDown();
            manager.get(30, TimeUnit.SECONDS);
            Response busy = waiting.get(30, TimeUnit.SECONDS);
            busy.then().statusCode(503).header("Retry-After", equalTo("2")).body("code", equalTo("pos.sale.busy")).body("params.size()", equalTo(0));
            assertFalse(busy.asString().contains("CREAM"));
        } finally {
            commit.countDown();
        }
        assertTrue(TenantContext.call("pos-retry", () -> store.get("PosSale", (String) sale.get("receipt_id"))).isEmpty());
        send("pos-retry", sale).then().statusCode(201);
        assertEquals(List.of("CREAM -1000 0 152"), rows(cost("pos-retry", sale)));
    }

    // --- Sent more than once ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-again/cashier")
    @SuppressWarnings("unchecked")
    void aSaleSentAgainIsOneSale() throws Exception {
        cafe("pos-again");
        String shift = shift("pos-again", "K1", AN);
        Map<String, Object> thrice = sale("pos-again", shift, "WATER 1 10000");
        send("pos-again", thrice).then().statusCode(201);
        for (int i = 0; i < 2; i++) send("pos-again", thrice).then().statusCode(200).header("Idempotent-Replay", equalTo("true")).body("name", equalTo(thrice.get("receipt_id")));
        Map<String, Object> parallel = sale("pos-again", shift, "WATER 1 10000");
        List<Integer> answers = this.<Integer>atOnce(10, () -> send("pos-again", parallel).statusCode());
        assertEquals(1, answers.stream().filter(s -> s == 201).count(), answers.toString());
        assertEquals(9, answers.stream().filter(s -> s == 200).count(), answers.toString());
        Map<String, Object> keyless = sale("pos-again", shift, "WATER 1 10000");   // the receipt's name is enough
        answers = this.<Integer>atOnce(10, () -> in("pos-again").body(text(keyless)).post("/api/doc/PosSale?submit=true").statusCode());
        assertEquals(1, answers.stream().filter(s -> s == 201).count(), answers.toString());
        assertEquals(9, answers.stream().filter(s -> s == 422).count(), answers.toString());
        assertEquals("97 420334", inStock("pos-again", "WATER", "W1"));
        TenantContext.run("pos-again", () -> assertEquals(3, store.find("PosSaleCost", Map.of("shift", shift), 10).size()));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-number/cashier")
    @SuppressWarnings("unchecked")
    void aReceiptNumberIsUsedOnce() throws Exception {
        cafe("pos-number");
        String shift = shift("pos-number", "K1", AN);
        Map<String, Object> first = sale("pos-number", shift, "WATER 1 10000");
        Map<String, Object> second = sale("pos-number", shift, "LATTE 1 45000");   // nothing in common that one could wait for
        second.put("receipt_number", first.get("receipt_number"));
        List<Response> answers = this.<Response>atOnce(1, () -> send("pos-number", first), () -> send("pos-number", second));
        assertEquals(List.of(201, 422), answers.stream().map(Response::statusCode).sorted().toList());
        answers.stream().filter(r -> r.statusCode() == 422).forEach(r -> r.then().body("details.code", contains("pos.sale.receipt-number-taken")));
        TenantContext.run("pos-number", () -> assertEquals(1, store.find("PosSale", Map.of("receipt_number", (String) first.get("receipt_number")), 10).size()));
    }

    // --- Returns ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-return/store-manager")
    void returnsGiveBackExactlyWhatWasSoldToTheLastDong() {
        cafe("pos-return");
        String shift = shift("pos-return", "K1", AN);
        Map<String, Object> sale = sale("pos-return", shift, "WATER 3 10000");
        sale.put("lines", List.of(Map.of("item", "WATER", "quantity", 3, "unit_price", 10_000, "discount", 5_000, "net", 25_000, "tax_rate", 8, "tax", 1_852)));
        sale.put("total", 25_000);
        sale.put("payments", List.of(cash(25_000)));
        Document original = sold("pos-return", sale);
        assertEquals("97 420333", inStock("pos-return", "WATER", "W1"));   // 3 of 100 worth 433333 left at 13000
        // Another purchase changes what a bottle costs today, not what these three cost
        TenantContext.run("pos-return", () -> stock.post("Test", "DEARER", clock.today(), List.of(received("WATER", "W1", "3", "BOTTLE", "9000"))));

        refused("pos-return", giveBack("pos-return", shift, original, 0, 1, 8_334, null), "pos.payment.total-differs payments");
        long[] money = {8_333, 8_333, 8_334};
        List<String> back = new ArrayList<>();
        long tax = 0;
        for (long refund : money) {
            Map<String, Object> r = giveBack("pos-return", shift, original, 0, 1, refund, null);
            Document saved = sold("pos-return", r);
            assertEquals(plain(refund), plain(saved.get("total")));
            assertEquals("true", saved.rows("lines").getFirst().getString("restock"));   // a bottle goes back on the shelf
            assertEquals(plain(10_000 - refund), plain(saved.get("discount")));
            tax += Long.parseLong(plain(saved.get("tax")));
            back.addAll(rows(cost("pos-return", r)));
        }
        assertEquals(1_852, tax);
        assertEquals(List.of("WATER 1 4333 152", "WATER 1 4333 152", "WATER 1 4334 152"), back);
        assertEquals("103 460333", inStock("pos-return", "WATER", "W1"));   // 420333 + 27000 + 13000
        refused("pos-return", giveBack("pos-return", shift, original, 0, 1, 1, null), "pos.return.too-many-pieces lines[0].quantity");
        for (String url : List.of("/cancel", "/amend")) in("pos-return").post("/api/doc/PosSale/" + original.name() + url).then().statusCode(not(equalTo(200)));
        TenantContext.run("pos-return", () -> assertEquals("pos.sale.no-cancel",
                assertThrows(DocValidationException.class, () -> store.cancel("PosSale", original.name())).messages().getFirst().code()));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-restock/store-manager")
    void aMadeDrinkIsNotRestockedUnlessSomebodySaysSo() {
        cafe("pos-restock");
        String shift = shift("pos-restock", "K1", AN);
        Document original = sold("pos-restock", sale("pos-restock", shift, "LATTE 3 45000", "WATER 2 10000"));
        assertEquals("99.4 2982000", inStock("pos-restock", "MILK", "W1"));
        Map<String, Object> plain = giveBack("pos-restock", shift, original, 0, 1, 45_000, null);
        assertEquals("false", sold("pos-restock", plain).rows("lines").getFirst().getString("restock"));
        assertEquals(List.of(), rows(cost("pos-restock", plain)));
        assertEquals("99.4 2982000", inStock("pos-restock", "MILK", "W1"));

        // Two rows for one line: one drink was never made, the other was
        Map<String, Object> both = giveBack("pos-restock", shift, original, 0, 1, 90_000, true);
        String line = original.rows("lines").getFirst().id();
        both.put("lines", List.of(Map.of("item", "LATTE", "original_line", line, "quantity", 1, "restock", true), Map.of("item", "LATTE", "original_line", line, "quantity", 1)));
        sold("pos-restock", both);
        assertEquals("99.6 2988000", inStock("pos-restock", "MILK", "W1"));
        Map<String, Object> again = giveBack("pos-restock", shift, original, 1, 1, 10_000, false);   // the bottle broke
        sold("pos-restock", again);
        assertEquals(List.of(), rows(cost("pos-restock", again)));

        Map<String, Object> wrongItem = giveBack("pos-restock", shift, original, 1, 1, 10_000, null);
        wrongItem.put("lines", List.of(Map.of("item", "WATER", "original_line", line, "quantity", 1)));
        refused("pos-restock", wrongItem, "pos.return.line-unknown lines[0].original_line");
        refused("pos-restock", giveBack("pos-restock", shift, saved("pos-restock", again), 0, 1, 10_000, null), "pos.return.not-a-sale original");   // a return of a return
        Map<String, Object> notAReturn = sale("pos-restock", shift, "WATER 1 10000");
        notAReturn.put("original", original.name());
        refused("pos-restock", notAReturn, "pos.sale.only-for-returns original");
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-draft/store-manager")
    void aDraftShowsWhatAReturnWillPay() {
        cafe("pos-draft");
        String shift = shift("pos-draft", "K1", BINH);   // the cashier's drawer pays, the manager decides
        Map<String, Object> sale = sale("pos-draft", shift, "WATER 2 10000");
        Document original = TenantContext.call("pos-draft", () -> store.submit("PosSale", store.insert("PosSale", sale, BINH).name())).orElseThrow();
        refused("pos-draft", sale("pos-draft", shift, "WATER 1 10000"), "pos.sale.not-your-shift shift");   // selling there is not a manager's either
        Map<String, Object> r = giveBack("pos-draft", shift, original, 0, 2, 0, null);
        String url = "/api/doc/PosSale";
        in("pos-draft").body(text(r)).post(url).then().statusCode(201).body("docstatus", equalTo(0)).body("data.total", equalTo(20_000)).body("data.lines[0].net", equalTo(20_000));
        assertEquals("98 424666", inStock("pos-draft", "WATER", "W1"));
        in("pos-draft").body(text(Map.of("payments", List.of(cash(20_000))))).put(url + "/" + r.get("receipt_id")).then().statusCode(200);
        in("pos-draft").post(url + "/" + r.get("receipt_id") + "/submit").then().statusCode(200).body("docstatus", equalTo(1)).body("owner", equalTo(AN));
        assertEquals("100 433333", inStock("pos-draft", "WATER", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-race/store-manager")
    @SuppressWarnings("unchecked")
    void twoReturnsOfOneLineAtOnceDoNotRefundItTwice() throws Exception {
        cafe("pos-race");
        String shift = shift("pos-race", "K1", AN);
        for (int round = 0; round < 5; round++) {
            Document original = sold("pos-race", sale("pos-race", shift, "WATER 1 10000"));
            Map<String, Object> one = giveBack("pos-race", shift, original, 0, 1, 10_000, null);
            Map<String, Object> two = giveBack("pos-race", shift, original, 0, 1, 10_000, null);
            List<Response> answers = this.<Response>atOnce(1, () -> send("pos-race", one), () -> send("pos-race", two));
            assertEquals(List.of(201, 422), answers.stream().map(Response::statusCode).sorted().toList());
            answers.stream().filter(a -> a.statusCode() == 422).forEach(a -> a.then().body("details.code", contains("pos.return.too-many-pieces")));
        }
        assertEquals("100 433333", inStock("pos-race", "WATER", "W1"));
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-reval/store-manager")
    void aReturnIntoAShortageWritesDownTheRevaluation() {
        cafe("pos-reval");
        String shift = shift("pos-reval", "K1", AN);
        Map<String, Balance> before = balances("pos-reval", "W1");
        Document original = sold("pos-reval", sale("pos-reval", shift, "WATER 90 10000"));   // at 4333 and a third
        sold("pos-reval", sale("pos-reval", shift, "WATER 40 10000"));   // 30 short, taken at the last rate
        TenantContext.run("pos-reval", () -> stock.post("Test", "DEARER", clock.today(), List.of(received("WATER", "W1", "10", "BOTTLE", "9000"))));
        Balance dearer = TenantContext.call("pos-reval", () -> stock.balance("WATER", "W1"));
        Map<String, Object> r = giveBack("pos-reval", shift, original, 0, 45, 450_000, null);
        sold("pos-reval", r);
        List<String> rows = rows(cost("pos-reval", r));
        assertEquals("WATER 45 195000 152", rows.getFirst());
        Balance after = TenantContext.call("pos-reval", () -> stock.balance("WATER", "W1"));
        BigDecimal written = cost("pos-reval", r).rows("rows").stream().map(x -> new BigDecimal(x.getString("value"))).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(plain(after.value().subtract(dearer.value())), plain(written));
        assertEquals(before.keySet(), balances("pos-reval", "W1").keySet());
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-norefund/cashier")
    void aCashierCannotTakeGoodsBack() {
        cafe("pos-norefund");
        String shift = shift("pos-norefund", "K1", AN);
        Document original = sold("pos-norefund", sale("pos-norefund", shift, "WATER 1 10000"));
        Map<String, Object> r = giveBack("pos-norefund", shift, original, 0, 1, 10_000, null);
        send("pos-norefund", r).then().statusCode(403).body("code", equalTo("pos.return.not-allowed"));
        in("pos-norefund").body(text(r)).post("/api/doc/PosSale").then().statusCode(403);   // nor write a draft
        mcp("pos-norefund", "create_document", "{\"doctype\":\"PosSale\",\"data\":" + text(r) + "}").body("result.isError", equalTo(true))
                .body("result.structuredContent.code", equalTo("pos.return.not-allowed"));
        // One that somebody else drafted is not theirs to see, and submitting it is refused in the hook as well
        in("pos-norefund").post("/api/doc/PosSale/" + original.name() + "/cancel").then().statusCode(403);
        assertEquals("99 429000", inStock("pos-norefund", "WATER", "W1"));
    }

    // --- Who sees what ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-own/cashier")
    void aCashierReadsTheirOwnSalesAndNoCosts() {
        cafe("pos-own");
        String own = shift("pos-own", "K1", AN);
        String theirs = shift("pos-own", "K2", BINH);
        Map<String, Object> mine = sale("pos-own", own, "LATTE 1 45000");
        sold("pos-own", mine);
        Map<String, Object> other = sale("pos-own", theirs, "LATTE 1 45000");
        TenantContext.run("pos-own", () -> store.submit("PosSale", store.insert("PosSale", other, BINH).name()));
        in("pos-own").get("/api/doc/PosSale").then().statusCode(200).body("name", contains(mine.get("receipt_id")));
        in("pos-own").get("/api/doc/PosSale/" + other.get("receipt_id")).then().statusCode(404);
        in("pos-own").get("/api/doc/PosShift").then().statusCode(200).body("name", contains(own));
        in("pos-own").get("/api/doc/PosShift/" + theirs).then().statusCode(404);
        in("pos-own").get("/api/doc/PosSaleCost").then().statusCode(403);
        in("pos-own").get("/api/doc/PosSaleCost/" + mine.get("receipt_number")).then().statusCode(403);
        in("pos-own").body("{}").post("/api/doc/PosSaleCost").then().statusCode(403);
        in("pos-own").get("/api/stock/balances").then().statusCode(403);

        mcp("pos-own", "search_documents", "{\"doctype\":\"PosSale\"}").body("result.structuredContent.items", hasSize(1));
        mcp("pos-own", "get_document", "{\"doctype\":\"PosSale\",\"name\":\"" + other.get("receipt_id") + "\"}").body("result.isError", equalTo(true));
        for (String call : List.of("search_documents {\"doctype\":\"PosSaleCost\"}", "get_document {\"doctype\":\"PosSaleCost\",\"name\":\"" + mine.get("receipt_number") + "\"}")) {
            mcp("pos-own", call.split(" ")[0], call.split(" ")[1]).body("result.isError", equalTo(true)).body("result.structuredContent.code", equalTo("permission.read"));
        }
        mcp("pos-own", "list_doctypes", "{}").body("result.structuredContent.items.name", hasItem("PosSale")).body("result.structuredContent.items.name", not(hasItem("PosSaleCost")));
    }

    @Test
    @TestSecurity(user = "u-books", roles = "/tenants/pos-books/accountant")
    void anAccountantReadsEverythingAndWritesNothing() {
        cafe("pos-books");
        String shift = shift("pos-books", "K1", AN);
        Map<String, Object> sale = sale("pos-books", shift, "LATTE 1 45000");
        TenantContext.run("pos-books", () -> store.submit("PosSale", store.insert("PosSale", sale, AN).name()));
        for (String doctype : List.of("PosRegister", "PosShift", "PosSale", "PosSaleCost")) {
            in("pos-books").get("/api/doc/" + doctype).then().statusCode(200).body("size()", equalTo(doctype.equals("PosRegister") ? 3 : 1));
            in("pos-books").body("{}").post("/api/doc/" + doctype).then().statusCode(403);
        }
        in("pos-books").queryParam("stock_check", "Refused").get("/api/doc/PosSaleCost").then().statusCode(200).body("size()", equalTo(0));
    }

    @Test
    @TestSecurity(user = "u-bot", roles = "/tenants/pos-bot/release-bot")
    void theReleaseBotWritesNothing() {
        cafe("pos-bot");
        for (String doctype : List.of("PosRegister", "PosShift", "PosSale", "PosSaleCost")) {
            in("pos-bot").body("{}").post("/api/doc/" + doctype).then().statusCode(403);
            mcp("pos-bot", "create_document", "{\"doctype\":\"" + doctype + "\",\"data\":{}}").body("result.isError", equalTo(true))
                    .body("result.structuredContent.code", equalTo("permission.create"));
        }
    }

    @Test
    @TestSecurity(user = AN, roles = {"/tenants/pos-ta/store-manager", "/tenants/pos-tb/store-manager"})
    void anotherTenantSeesNothing() {
        cafe("pos-ta");
        cafe("pos-tb");
        String shiftA = shift("pos-ta", "K1", AN);
        Map<String, Object> sale = sale("pos-ta", shiftA, "WATER 1 10000");
        Document original = sold("pos-ta", sale);
        for (String doctype : List.of("PosShift", "PosSale", "PosSaleCost")) in("pos-tb").get("/api/doc/" + doctype).then().statusCode(200).body("size()", equalTo(0));
        in("pos-tb").get("/api/doc/PosSale/" + original.name()).then().statusCode(404);
        in("pos-tb").get("/api/doc/PosSaleCost/" + sale.get("receipt_number")).then().statusCode(404);
        int rows = TenantContext.call("pos-tb", () -> tx.inTenantTx(conn -> {
            try (var rs = conn.createStatement().executeQuery("SELECT count(*) FROM astra_doc WHERE doctype IN ('PosShift', 'PosSale', 'PosSaleCost')")) {
                rs.next();
                return rs.getInt(1);
            }
        }));
        assertEquals(0, rows);
        String shiftB = shift("pos-tb", "K1", AN);   // the same register, number and receipt are free there
        refused("pos-tb", giveBack("pos-tb", shiftB, original, 0, 1, 10_000, null), "pos.return.not-a-sale original");
        sale.put("shift", shiftB);
        sold("pos-tb", sale);
        assertEquals("99 429000", inStock("pos-ta", "WATER", "W1"));
        assertEquals("99 429000", inStock("pos-tb", "WATER", "W1"));
    }

    // --- Many at once ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-two/cashier")
    void twoRegistersSellTheSameItemsAtOnce() throws Exception {
        cafe("pos-two");
        Map<String, Balance> before = balances("pos-two", "W1");
        String one = shift("pos-two", "K1", AN);
        String two = shift("pos-two", "K2", AN);
        List<Callable<Integer>> work = new ArrayList<>();
        for (int i = 0; i < 15; i++) {   // the same items, listed in opposite orders
            Map<String, Object> a = sale("pos-two", one, "WATER 1 10000", "LATTE 1 45000");
            Map<String, Object> b = sale("pos-two", two, "LATTE 1 45000", "WATER 1 10000");
            work.add(() -> send("pos-two", a).statusCode());
            work.add(() -> send("pos-two", b).statusCode());
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            for (Future<Integer> f : pool.invokeAll(work)) assertEquals(201, f.get());
        }
        assertTrue(inStock("pos-two", "WATER", "W1").startsWith("70 "));
        assertTrue(inStock("pos-two", "MILK", "W1").startsWith("94 "));
        assertCostsEqualStock("pos-two", "W1", "152", before);
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-close/cashier")
    void aShiftThatClosesWaitsForItsSalesAndRefusesTheNext() throws Exception {
        cafe("pos-close");
        String shift = shift("pos-close", "K1", AN);
        AtomicInteger accepted = new AtomicInteger();
        CountDownLatch some = new CountDownLatch(10);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<Response>> refusals = IntStream.range(0, 2).mapToObj(t -> pool.submit(() -> {
                for (int i = 0; i < 1000; i++) {
                    Response r = send("pos-close", sale("pos-close", shift, "WATER 1 10000"));
                    if (r.statusCode() != 201) return r;
                    accepted.incrementAndGet();
                    some.countDown();
                }
                throw new AssertionError("the shift never closed");
            })).toList();
            assertTrue(some.await(60, TimeUnit.SECONDS));
            int counted = TenantContext.call("pos-close", () -> tx.inTenantTx(conn -> {   // in the order that closing has to take
                store.lock("InventoryAccounts", "inventory-accounts", LockMode.SHARED);
                close(shift);
                int found = store.find("PosSale", Map.of("shift", shift, "docstatus", "1"), 5000).size();
                Thread.sleep(300);   // sales that arrive now have to wait
                return found;
            }));
            for (Future<Response> f : refusals) f.get(60, TimeUnit.SECONDS).then().statusCode(422).body("details.code", contains("pos.shift.closed"));
            assertEquals(accepted.get(), counted);
            assertEquals(100 - counted + "", inStock("pos-close", "WATER", "W1").split(" ")[0]);
        }
    }

    @Test
    @TestSecurity(user = AN, roles = "/tenants/pos-mix/store-manager")
    void salesReturnsStockDocumentsAndSettingsAtOnceNeverDeadlock() throws Exception {
        cafe("pos-mix");
        String shift = shift("pos-mix", "K1", AN);
        List<Document> originals = IntStream.range(0, 10).mapToObj(i -> sold("pos-mix", sale("pos-mix", shift, "WATER 2 10000", "LATTE 2 45000"))).toList();
        List<Callable<String>> work = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Map<String, Object> s = sale("pos-mix", shift, "LATTE 1 45000", "WATER 1 10000");
            work.add(() -> String.valueOf(send("pos-mix", s).statusCode()));
            Map<String, Object> r = giveBack("pos-mix", shift, originals.get(i % 10), i < 10 ? 0 : 1, 1, i < 10 ? 10_000 : 45_000, true);
            work.add(() -> String.valueOf(send("pos-mix", r).statusCode()));
            int n = i;
            work.add(() -> TenantContext.call("pos-mix", () -> {
                Map<String, Object> entry = Map.of("purpose", n % 2 == 0 ? "Receipt" : "Issue", "warehouse", "W1", "items", List.of(
                        n % 2 == 0 ? Map.of("item", "WATER", "qty", 3, "unit", "BOTTLE", "unit_cost", 5000 + n) : Map.of("item", "WATER", "qty", 1, "unit", "BOTTLE"),
                        n % 2 == 0 ? Map.of("item", "MILK", "qty", 1, "unit", "L", "unit_cost", 31_000) : Map.of("item", "MILK", "qty", 1, "unit", "L")));
                store.submit("StockEntry", store.insert("StockEntry", entry, "fixture").name());
                return "201";
            }));
            if (i % 5 == 0) work.add(() -> TenantContext.call("pos-mix", () -> {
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
    @TestSecurity(user = AN, roles = "/tenants/pos-agree/store-manager")
    void stockAndCostsAgreeAfterAMixOfSalesAndReturns() {
        cafe("pos-agree");
        Map<String, Map<String, Balance>> before = Map.of("W1", balances("pos-agree", "W1"), "W2", balances("pos-agree", "W2"));
        String one = shift("pos-agree", "K1", AN);
        String two = shift("pos-agree", "K3", AN);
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
                Map<String, Object> s = sale("pos-agree", shift, "LATTE " + lattes + " 45000 " + (random.nextBoolean() ? "SIZE:M,EXTRA:SHOT" : "SUGAR:NONE"), "WATER " + waters + " 10001");
                Document sold = sold("pos-agree", s);
                left.put(sold, new int[] {lattes, waters});
                paid.put(sold, new long[2]);
                continue;
            }
            int quantity = 1 + random.nextInt(left.get(original)[index]);
            Map<String, Object> r = giveBack("pos-agree", shift, original, index, quantity, quantity * (index == 0 ? 45_000L : 10_001L), random.nextInt(4) == 0 ? null : (Boolean) true);
            sold("pos-agree", r);
            left.get(original)[index] -= quantity;
        }
        assertCostsEqualStock("pos-agree", "W1", "152", before.get("W1"));
        assertCostsEqualStock("pos-agree", "W2", "156", before.get("W2"));

        // Everything given back at once, all of it restocked: the original's cost is reversed exactly
        Document whole = sold("pos-agree", sale("pos-agree", one, "LATTE 7 45000"));
        Map<String, BigDecimal> net = new TreeMap<>();
        for (int quantity : new int[] {2, 4, 1}) {
            Map<String, Object> r = giveBack("pos-agree", one, whole, 0, quantity, quantity * 45_000L, true);
            sold("pos-agree", r);
            sum(cost("pos-agree", r), net);
        }
        sum(cost("pos-agree", Map.of("receipt_number", whole.getString("receipt_number"))), net);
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
    @TestSecurity(user = AN, roles = "/tenants/pos-speed/cashier")
    void aSaleOfTenLinesIsQuick() {
        cafe("pos-speed");
        String shift = shift("pos-speed", "K1", AN);
        String[] lines = IntStream.range(0, 10).mapToObj(i -> i % 2 == 0 ? "LATTE 1 55000 SIZE:L" : "WATER 1 10000").toArray(String[]::new);
        List<Long> micros = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            Map<String, Object> sale = sale("pos-speed", shift, lines);
            long start = System.nanoTime();
            send("pos-speed", sale).then().statusCode(201);
            if (i >= 20) micros.add((System.nanoTime() - start) / 1000);
        }
        micros.sort(null);
        System.out.printf("PosSale of 10 lines, created and submitted over HTTP: median %.1f ms, 95th percentile %.1f ms%n", micros.get(50) / 1000.0, micros.get(95) / 1000.0);
        assertTrue(micros.get(50) < 1_000_000, "median " + micros.get(50) + " µs");
    }
}
