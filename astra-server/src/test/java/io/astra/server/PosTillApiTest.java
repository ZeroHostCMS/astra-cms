package io.astra.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.astra.doctype.stock.StockLedgerStore;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import io.quarkus.security.runtime.QuarkusPrincipal;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestIdentityAssociation;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a till asks of the server in a day, over HTTP only and in the order it asks, as a cashier and as a store manager. */
@QuarkusTest
class PosTillApiTest {

    private static final String AN = "u-an";
    private static final String BINH = "u-binh";
    private static final String MANAGER = "u-manager";
    private static final String BOOKS = "u-books";

    private static final String CHANGES = "PosBankAccountChange?account=all-stores";

    @Inject DocumentStore store;
    @Inject StockLedgerStore stock;
    @Inject TenantTransactions tx;
    @Inject BusinessClock clock;
    @Inject ObjectMapper json;
    @Inject TestIdentityAssociation identity;

    // --- A café with a menu ---

    /** A latte for 45,000, or 55,000 as a large one, and water for 10,000, all with 8 % VAT. K1 and K2 are not bound yet. */
    private void cafe(String tenant) {
        TenantContext.run(tenant, () -> {
            for (String unit : List.of("L", "CUP", "BOTTLE")) store.insert("UoM", Map.of("code", unit, "title", unit, "allow_fractions", unit.equals("L")), "fixture");
            store.insert("Company", Map.of("legal_name", "Cafe", "tax_code", "0100000000", "address", "Hà Nội", "tax_method", "Deduction"), "fixture");
            store.insert("Store", Map.of("code", "S1", "title", "Café", "address", "1 Hàng Bài"), "fixture");
            store.insert("Warehouse", Map.of("code", "W1", "title", "Bar"), "fixture");
            store.insert("TaxCategory", Map.of("code", "VAT8", "receipt_label", "VAT 8%", "rate_percent", 8), "fixture");
            store.insert("ItemGroup", Map.of("code", "DRINKS", "title", "Đồ uống"), "fixture");
            store.insert("Item", Map.of("code", "MILK", "title", "Milk", "group", "DRINKS", "stock_unit", "L", "stocked", true), "fixture");
            store.insert("Item", Map.of("code", "LATTE", "title", "Latte", "group", "DRINKS", "stock_unit", "CUP", "sellable", true, "sale_price", 45_000, "tax_category", "VAT8"), "fixture");
            store.insert("Item", Map.of("code", "WATER", "title", "Nước suối", "group", "DRINKS", "stock_unit", "BOTTLE", "stocked", true, "sellable", true, "sale_price", 10_000,
                    "tax_category", "VAT8"), "fixture");
            store.insert("ModifierGroup", Map.of("code", "SIZE", "title", "Cỡ", "min_choices", 1, "applies_to", List.of(Map.of("item", "LATTE")),
                    "options", List.of(Map.of("code", "M", "title", "Vừa"), Map.of("code", "L", "title", "Lớn", "price_change", 10_000))), "fixture");
            store.submit("Recipe", store.insert("Recipe", Map.of("item", "LATTE", "ingredients", List.of(Map.of("item", "MILK", "quantity", 0.2, "unit", "L"))), "fixture").name());
            for (String a : List.of("152 Asset", "1111 Asset", "1121 Asset", "1381 Asset", "3381 Liability", "331 Liability", "33311 Liability", "5111 Income", "632 Expense", "642 Expense")) {
                store.insert("Account", Map.of("account_number", a.split(" ")[0], "account_name", a, "root_type", a.split(" ")[1]), "fixture");
            }
            store.insert("InventoryAccounts", Map.of("inventory_account", "152", "cost_of_goods_sold", "632", "receipt_counterpart", "331", "issue_expense", "642",
                    "count_shortage", "1381", "count_surplus", "3381"), "fixture");
            store.insert("PosAccounts", Map.of("cash", "1111", "bank", "1121", "revenue", "5111", "vat_payable", "33311", "cash_shortage", "1381", "cash_surplus", "3381",
                    "difference_limit", 5_000), "fixture");
            store.submit("StockEntry", store.insert("StockEntry", Map.of("purpose", "Receipt", "warehouse", "W1", "items", List.of(
                    Map.of("item", "MILK", "qty", 10, "unit", "L", "unit_cost", 30_000), Map.of("item", "WATER", "qty", 100, "unit", "BOTTLE", "unit_cost", 4_000))), "fixture").name());
            for (String k : List.of("K1", "K2")) {
                store.insert("PosRegister", Map.of("receipt_prefix", k, "title", "Quầy " + k, "store", "S1", "warehouse", "W1", "takes_vietqr", true), "fixture");
            }
        });
    }

    // --- Who asks ---

    /** From here on every request is this person's. */
    private void signIn(String tenant, String user, String role) {
        identity.setTestIdentity(QuarkusSecurityIdentity.builder().setPrincipal(new QuarkusPrincipal(user)).addRole("/tenants/" + tenant + "/" + role).build());
    }

    private RequestSpecification in(String tenant) { return given().header("X-Astra-Tenant", tenant).contentType("application/json"); }

    private String text(Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private ValidatableResponse get(String tenant, String path) { return in(tenant).get("/api/doc/" + path).then(); }

    private ValidatableResponse post(String tenant, String path, Object body) { return in(tenant).body(text(body)).post("/api/doc/" + path).then(); }

    private ValidatableResponse put(String tenant, String path, Object body) { return in(tenant).body(text(body)).put("/api/doc/" + path).then(); }

    // --- What a till does ---

    private void bind(String tenant, String register, String device) {
        int version = get(tenant, "PosRegister/" + register).statusCode(200).extract().path("version");
        in(tenant).header("If-Match", "\"" + version + "\"").body(text(Map.of("device", device))).put("/api/doc/PosRegister/" + register).then().statusCode(200)
                .body("data.device", equalTo(fingerprint(device)));
    }

    /** What a till calculates of its own code to find its register, by the documented form and not with the server's class. */
    private static String fingerprint(String device) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(device.getBytes(StandardCharsets.UTF_8));
            return "sha256:%064x".formatted(new BigInteger(1, hash));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Response opened(String tenant, String register, String device) {
        return post(tenant, "PosShift", Map.of("register", register, "device", device, "opening_cash", 500_000)).statusCode(201).extract().response();
    }

    /** Seconds between the server's clock, as it tells it in every answer, and this one. */
    private static long clockDifference(Response answer) {
        return Math.abs(Duration.between(ZonedDateTime.parse(answer.getHeader("Date"), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant(), Instant.now()).toSeconds());
    }

    /** Asks for the current book as often as it likes and has its version either way. */
    private String book(String tenant) {
        Response r = post(tenant, "PosPriceBook", Map.of()).extract().response();
        if (r.statusCode() == 201) return r.path("name");
        assertEquals(409, r.statusCode(), r.asString());
        assertEquals("pos.price-book.unchanged", r.path("code"));
        return r.path("params.version");
    }

    private static String id() {
        UUID random = UUID.randomUUID();
        return new UUID(System.currentTimeMillis() << 16 | 0x7000 | random.getMostSignificantBits() & 0xfff, random.getLeastSignificantBits()).toString();
    }

    private Map<String, Object> receipt(Response shift, int counter) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("receipt_id", id());
        String day = LocalDate.parse(shift.path("data.business_date")).format(DateTimeFormatter.ofPattern("yyMMdd"));
        r.put("receipt_number", "%s-%s-%04d".formatted((String) shift.path("data.register"), day, counter));
        r.put("shift", shift.path("name"));
        r.put("device_time", OffsetDateTime.parse(shift.path("data.opened_at")).plusSeconds(counter).toString());
        r.put("clock_offset", 0);
        return r;
    }

    /** Two large lattes, 110,000 with 8,148 VAT, and a bottle of water, 10,000 with 741. */
    private Map<String, Object> sale(Response shift, int counter, String book, List<Map<String, Object>> payments) {
        Map<String, Object> r = receipt(shift, counter);
        r.put("price_book", book);
        r.put("lines", List.of(Map.of("item", "LATTE", "quantity", 2, "options", "SIZE:L", "unit_price", 55_000, "discount", 0, "net", 110_000, "tax_rate", 8, "tax", 8_148),
                Map.of("item", "WATER", "quantity", 1, "unit_price", 10_000, "discount", 0, "net", 10_000, "tax_rate", 8, "tax", 741)));
        r.put("total", 120_000);
        r.put("payments", payments);
        return r;
    }

    private static final List<Map<String, Object>> CASH = List.of(Map.of("method", "Cash", "amount", 120_000, "tendered", 200_000));
    private static final List<Map<String, Object>> VIETQR = List.of(Map.of("method", "VietQR", "amount", 120_000, "confirmed", true));

    private ValidatableResponse send(String tenant, Map<String, Object> receipt) {
        return in(tenant).header("Idempotency-Key", receipt.get("receipt_id")).body(text(receipt)).post("/api/doc/PosSale?submit=true").then();
    }

    private static Map<String, Object> late(Map<String, Object> receipt) {
        Map<String, Object> out = new LinkedHashMap<>(receipt);
        out.put("late", true);
        return out;
    }

    private static Map<String, Object> back(Map<String, Object> receipt, String original, String row, int quantity) {
        receipt.putAll(Map.of("kind", "Return", "original", original, "lines", List.of(Map.of("item", "WATER", "original_line", row, "quantity", quantity)), "payments", List.of()));
        return receipt;
    }

    // --- The day ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/till-day/cashier")
    void aDayAtTheTill() {
        String t = "till-day";
        cafe(t);

        // Which registers there are, and who may bind one
        in(t).queryParam("active", true).get("/api/doc/PosRegister").then().statusCode(200).body("name", containsInAnyOrder("K1", "K2")).body("data.device", contains(nullValue(), nullValue()));
        put(t, "PosRegister/K1", Map.of("device", "till-1")).statusCode(403).body("code", equalTo("permission.write-document"));
        post(t, "PosShift", Map.of("register", "K1", "device", "till-1", "opening_cash", 500_000)).statusCode(422).body("details.code", contains("pos.shift.device-other"));
        signIn(t, MANAGER, "store-manager");
        bind(t, "K1", "till-1");
        in(t).header("If-Match", "\"1\"").body(text(Map.of("device", "till-9"))).put("/api/doc/PosRegister/K1").then().statusCode(422).body("details.code", contains("doc.concurrent-modification"));
        post(t, "PosBankAccount", Map.of("bank_bin", "970436", "account_number", "1", "holder", "MANAGER")).statusCode(403).body("code", equalTo("permission.create"));
        signIn(t, BOOKS, "accountant");
        post(t, "PosBankAccount", Map.of("bank_bin", "970436", "account_number", "0000000000", "holder", "CAFE")).statusCode(201).body("name", equalTo("all-stores"));

        // What is printed on every receipt, and where VietQR payments go
        signIn(t, AN, "cashier");
        get(t, "Company/company").statusCode(200).body("data.legal_name", equalTo("Cafe")).body("data.tax_code", equalTo("0100000000"));
        get(t, "Store/S1").statusCode(200).body("data.title", equalTo("Café")).body("data.address", equalTo("1 Hàng Bài"));
        in(t).queryParam("active", true).get("/api/doc/PosBankAccount").then().statusCode(200).body("size()", equalTo(1)).body("[0].data.store", nullValue())
                .body("[0].data.bank_bin", equalTo("970436")).body("[0].data.account_number", equalTo("0000000000")).body("[0].data.holder", equalTo("CAFE"));

        // Opening
        in(t).queryParam("register", "K1").queryParam("docstatus", 0).get("/api/doc/PosShift").then().statusCode(200).body("$", empty());
        Response shift = opened(t, "K1", "till-1");
        shift.then().body("docstatus", equalTo(0)).body("data.first_counter", equalTo(1)).body("data.cashier", equalTo(AN)).body("data.takes_vietqr", equalTo(true))
                .body("data.opening_cash", equalTo(500_000)).body("data.opened_at", notNullValue());
        String name = shift.path("name");
        post(t, "PosShift", Map.of("register", "K1", "device", "till-1", "opening_cash", 500_000)).statusCode(422).body("details.code", contains("pos.shift.already-open"));
        in(t).queryParam("register", "K1").queryParam("docstatus", 0).get("/api/doc/PosShift").then().statusCode(200).body("name", contains(name));   // the answer was lost

        // The price book
        String book = book(t);
        assertEquals(book, book(t));
        assertTrue(clockDifference(post(t, "PosPriceBook", Map.of()).statusCode(409).extract().response()) < 60);   // a till measures its own clock with it
        get(t, "PosPriceBook/" + book).statusCode(200).body("data.content.currency", equalTo("VND")).body("data.content.items.code", hasItem("LATTE"))
                .body("data.content.modifiers[0].options[1].code", equalTo("SIZE:L"));

        // Selling, and sending again
        Map<String, Object> first = sale(shift, 1, book, CASH);
        send(t, first).statusCode(201).body("docstatus", equalTo(1)).body("data.price_check", equalTo("OK")).body("data.payments[0].change", equalTo(80_000)).body("data.sent_by", nullValue());
        send(t, first).statusCode(200).header("Idempotent-Replay", equalTo("true")).body("name", equalTo(first.get("receipt_id")));
        Map<String, Object> changed = new HashMap<>(first);
        changed.put("clock_offset", 1);
        send(t, changed).statusCode(409).body("code", equalTo("doc.idempotency.conflict"));
        Map<String, Object> second = sale(shift, 2, book, VIETQR);
        send(t, second).statusCode(201).body("data.payments[0].confirmed_by", equalTo(AN));
        Map<String, Object> taken = sale(shift, 2, book, CASH);
        send(t, taken).statusCode(422).body("details.code", contains("pos.sale.receipt-number-taken"));

        // Finding a receipt
        String water = in(t).queryParam("printed_number", first.get("receipt_number")).queryParam("docstatus", 1).get("/api/doc/PosSale").then().statusCode(200)
                .body("name", contains(first.get("receipt_id"))).extract().path("[0].data.lines[1].row_id");
        send(t, back(receipt(shift, 3), (String) first.get("receipt_id"), water, 1)).statusCode(403).body("code", equalTo("pos.return.not-allowed"));

        // A manager looks at a return, changes their mind about it, and gives the money back from the cashier's drawer
        signIn(t, MANAGER, "store-manager");
        Map<String, Object> look = back(receipt(shift, 3), (String) first.get("receipt_id"), water, 1);
        post(t, "PosSale", look).statusCode(201).body("docstatus", equalTo(0)).body("data.total", equalTo(10_000)).body("data.tax", equalTo(741)).body("data.lines[0].restock", equalTo(true));
        put(t, "PosSale/" + look.get("receipt_id"), Map.of("lines", List.of(Map.of("item", "WATER", "original_line", water, "quantity", 1, "restock", false)))).statusCode(200)
                .body("data.total", equalTo(10_000)).body("data.lines[0].restock", equalTo(false));
        put(t, "PosSale/" + look.get("receipt_id"), Map.of("lines", List.of(Map.of("item", "WATER", "original_line", water, "quantity", 2)))).statusCode(422)
                .body("details.code", contains("pos.return.too-many-pieces"));
        put(t, "PosSale/" + look.get("receipt_id"), Map.of("kind", "Sale")).statusCode(422).body("details.code", contains("pos.sale.kind-fixed"));
        Map<String, Object> given = back(receipt(shift, 3), (String) first.get("receipt_id"), water, 1);
        send(t, given).statusCode(422).body("details.code", contains("pos.payment.total-differs"));
        given.put("payments", List.of(Map.of("method", "Cash", "amount", 10_000)));
        send(t, given).statusCode(201).body("data.kind", equalTo("Return")).body("data.cashier", equalTo(AN)).body("data.sent_by", equalTo(MANAGER)).body("owner", equalTo(MANAGER));
        send(t, given).statusCode(200).header("Idempotent-Replay", equalTo("true"));

        // Counting and closing. 500,000 and 120,000 less 10,000 should be there; a manager's count would use up the cashier's
        signIn(t, AN, "cashier");
        in(t).post("/api/doc/PosShift/" + name + "/submit").then().statusCode(422).body("details.code", contains("pos.shift.not-counted"));
        put(t, "PosShift/" + name, Map.of("counted_cash", 600_000)).statusCode(200).body("data.counts", equalTo(1)).body("data.expected_cash", nullValue());
        in(t).post("/api/doc/PosShift/" + name + "/submit").then().statusCode(422).body("details.code", contains("pos.shift.difference-too-large"));
        put(t, "PosShift/" + name, Map.of("counted_cash", 609_000)).statusCode(200).body("data.counts", equalTo(2));
        put(t, "PosShift/" + name, Map.of("counted_cash", 610_000)).statusCode(422).body("details.code", contains("pos.shift.counted-too-often"));
        in(t).post("/api/doc/PosShift/" + name + "/submit").then().statusCode(200).body("docstatus", equalTo(1)).body("data.expected_cash", equalTo(610_000))
                .body("data.counted_cash", equalTo(609_000)).body("data.cash_difference", equalTo(-1_000)).body("data.sales_count", equalTo(2)).body("data.sales_total", equalTo(240_000))
                .body("data.returns_count", equalTo(1)).body("data.returns_total", equalTo(10_000)).body("data.cash_total", equalTo(110_000)).body("data.vietqr_total", equalTo(120_000))
                .body("data.drafts", equalTo(0)).body("data.needs_review", equalTo(false)).body("data.late_sales", nullValue());   // the return that was looked at counts nowhere
        in(t).post("/api/doc/PosShift/" + name + "/submit").then().statusCode(422).body("details.code", contains("doc.submitted-immutable"));   // the answer was lost
        get(t, "PosShift/" + name).statusCode(200).body("docstatus", equalTo(1)).body("data.cash_difference", equalTo(-1_000));

        // What arrives after that. The next shift begins after the numbers that the server knows
        Map<String, Object> third = sale(shift, 4, book, CASH);
        send(t, third).statusCode(422).body("details.code", contains("pos.shift.closed"));
        send(t, late(third)).statusCode(201).body("data.receipt_number", endsWith("-L")).body("data.printed_number", equalTo(third.get("receipt_number")));
        send(t, late(third)).statusCode(200).header("Idempotent-Replay", equalTo("true"));
        send(t, third).statusCode(409).body("code", equalTo("doc.idempotency.conflict"));
        get(t, "PosSale/" + third.get("receipt_id")).statusCode(200).body("docstatus", equalTo(1));
        opened(t, "K1", "till-1").then().body("data.first_counter", equalTo(5));
    }

    // --- Prices and times that somebody has to look at ---

    /** Writes fields into a stored document past the rules of the app, as an older version of it left them. */
    private void stored(String tenant, String doctype, String name, String fields) {
        TenantContext.run(tenant, () -> tx.inTenantTx(conn -> {
            try (var ps = conn.prepareStatement("UPDATE astra_doc SET data = data || ?::jsonb WHERE doctype = ? AND name = ?")) {
                ps.setString(1, fields);
                ps.setString(2, doctype);
                ps.setString(3, name);
                assertEquals(1, ps.executeUpdate());
            }
            return null;
        }));
    }

    private void waterCosts(String tenant, int price) { TenantContext.run(tenant, () -> store.update("Item", "WATER", Map.of("sale_price", price)).orElseThrow()); }

    /** A bottle of water in cash, with {@code rate} % VAT in the price. */
    private Map<String, Object> water(Response shift, int counter, String book, int price, int rate) {
        Map<String, Object> r = receipt(shift, counter);
        r.put("price_book", book);
        r.put("lines", List.of(Map.of("item", "WATER", "quantity", 1, "unit_price", price, "net", price, "tax_rate", rate, "tax", Math.round((double) price * rate / (100 + rate)))));
        r.put("total", price);
        r.put("payments", List.of(Map.of("method", "Cash", "amount", price)));
        return r;
    }

    /** Counts whatever amount and closes the shift, as a manager may. */
    private ValidatableResponse closed(String tenant, Response shift) {
        put(tenant, "PosShift/" + shift.path("name"), Map.of("counted_cash", 0)).statusCode(200);
        return in(tenant).post("/api/doc/PosShift/" + shift.path("name") + "/submit").then().statusCode(200);
    }

    @Test
    @TestSecurity(user = MANAGER, roles = "/tenants/till-old-book/store-manager")
    void pricesFromBeforeTheShiftAreMarkedAndTheShiftWithThem() {
        String t = "till-old-book";
        cafe(t);
        bind(t, "K1", "till-1");
        String old = book(t);
        waterCosts(t, 12_000);
        Response shift = opened(t, "K1", "till-1");
        send(t, water(shift, 1, old, 10_000, 8)).statusCode(201).body("data.price_check", equalTo("OldBook")).body("data.book_total", equalTo(10_000));   // nobody has asked for the new one yet
        String opening = book(t);
        assertEquals(opening, shift.path("data.price_book"));
        send(t, water(shift, 2, old, 10_000, 8)).statusCode(201).body("data.price_check", equalTo("OldBook"));
        send(t, water(shift, 3, old, 9_000, 8)).statusCode(201).body("data.price_check", equalTo("Mismatch"));
        send(t, water(shift, 4, opening, 12_000, 8)).statusCode(201).body("data.price_check", equalTo("OK"));
        Map<String, Object> latte = receipt(shift, 5);   // which costs the same in both
        latte.putAll(Map.of("price_book", old, "total", 55_000, "payments", List.of(Map.of("method", "Cash", "amount", 55_000)),
                "lines", List.of(Map.of("item", "LATTE", "quantity", 1, "options", "SIZE:L", "unit_price", 55_000, "net", 55_000, "tax_rate", 8, "tax", 4_074))));
        send(t, latte).statusCode(201).body("data.price_check", equalTo("OK"));

        closed(t, shift).body("data.prices_to_check", equalTo(3)).body("data.times_to_check", equalTo(0)).body("data.needs_review", equalTo(true));
        post(t, "PosShiftReview", Map.of("shift", shift.path("name"), "note", "The till had been offline since yesterday")).statusCode(201)
                .body("data.prices_to_check", equalTo(3)).body("data.times_to_check", equalTo(0)).body("data.drafts", equalTo(0));
        Map<String, Object> late = late(water(shift, 6, old, 10_000, 8));
        late.put("device_time", OffsetDateTime.parse(shift.path("data.opened_at")).minusMinutes(11).toString());
        send(t, late).statusCode(201).body("data.price_check", equalTo("OldBook")).body("data.time_differs", equalTo(true));
        get(t, "PosShift/" + shift.path("name")).body("data.prices_to_check", equalTo(4)).body("data.times_to_check", equalTo(1));
    }

    @Test
    @TestSecurity(user = MANAGER, roles = "/tenants/till-honest/store-manager")
    void aMenuThatChangesDuringTheShiftMarksNothing() {
        String t = "till-honest";
        cafe(t);
        bind(t, "K1", "till-1");
        bind(t, "K2", "till-2");
        String first = book(t);
        waterCosts(t, 12_000);
        String raised = book(t);
        Response shift = opened(t, "K1", "till-1");
        waterCosts(t, 15_000);
        String third = book(t);
        send(t, water(shift, 1, raised, 12_000, 8)).statusCode(201).body("data.price_check", equalTo("OK"));   // the till had no connection since it opened
        send(t, water(shift, 2, third, 15_000, 8)).statusCode(201).body("data.price_check", equalTo("OK"));
        waterCosts(t, 10_000);
        assertEquals(first, book(t));   // the menu went back to a book from before the shift
        send(t, water(shift, 3, first, 10_000, 8)).statusCode(201).body("data.price_check", equalTo("OK"));
        closed(t, shift).body("data.prices_to_check", equalTo(0)).body("data.times_to_check", equalTo(0)).body("data.needs_review", equalTo(false));

        // A shift that an earlier version opened noted no book, and its register held the code itself
        Response before = opened(t, "K2", "till-2");
        waterCosts(t, 20_000);
        stored(t, "PosShift", before.path("name"), "{\"price_book\":null,\"device\":\"till-2\"}");
        send(t, water(before, 1, raised, 12_000, 8)).statusCode(201).body("data.price_check", equalTo("OK"));
        closed(t, before).body("data.prices_to_check", equalTo(0)).body("data.needs_review", equalTo(false));
    }

    /** A shift from the evening on, over midnight, with a new VAT rate from then, all sent only the next day. */
    @Test
    @TestSecurity(user = MANAGER, roles = "/tenants/till-offline-night/store-manager")
    void aNightWithoutAConnectionAndANewVatRateMarkNothing() {
        String t = "till-offline-night";
        cafe(t);
        bind(t, "K1", "till-1");
        LocalDate today = TenantContext.call(t, () -> clock.today());
        TenantContext.run(t, () -> store.update("TaxCategory", "VAT8", Map.of("later_rates", List.of(Map.of("first_day", today.toString(), "rate_percent", 10)))).orElseThrow());
        String book = book(t);
        Response shift = opened(t, "K1", "till-1");
        ZonedDateTime midnight = TenantContext.call(t, () -> today.atTime(LocalTime.MIN).atZone(clock.zone()));
        stored(t, "PosShift", shift.path("name"), "{\"opened_at\":\"" + midnight.minusHours(3).toOffsetDateTime() + "\"}");
        waterCosts(t, 12_000);
        book(t);
        int counter = 0;
        for (int[] c : new int[][] {{-175, 8}, {-60, 8}, {-1, 8}, {0, 10}}) {   // minutes from midnight, and the rate then
            Map<String, Object> sale = water(shift, ++counter, book, 10_000, c[1]);
            sale.put("device_time", midnight.plusMinutes(c[0]).toOffsetDateTime().toString());
            send(t, sale).statusCode(201).body("data.price_check", equalTo("OK")).body("data.time_differs", equalTo(false));
        }
        closed(t, shift).body("data.sales_count", equalTo(4)).body("data.prices_to_check", equalTo(0)).body("data.times_to_check", equalTo(0)).body("data.needs_review", equalTo(false));
    }

    @Test
    @TestSecurity(user = MANAGER, roles = "/tenants/till-names/store-manager")
    void whoeverLooksAtAShiftIsToldWhoSentItsReceipts() {
        String t = "till-names";
        cafe(t);
        bind(t, "K1", "till-1");
        String book = book(t);
        signIn(t, AN, "cashier");
        Response shift = opened(t, "K1", "till-1");
        send(t, sale(shift, 1, book, CASH)).statusCode(201);
        signIn(t, MANAGER, "store-manager");
        Map<String, Object> sent = sale(shift, 2, book, CASH);   // nothing else is unusual about it
        send(t, sent).statusCode(201).body("data.price_check", equalTo("OK"));
        in(t).header("Accept", "application/json, text/event-stream").body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"pos_shift_explain\",\"arguments\":{\"shift\":\""
                        + shift.path("name") + "\"}}}").post("/mcp").then().statusCode(200).body("result.structuredContent.sent_by_somebody_else.count", equalTo(1))
                .body("result.structuredContent.sent_by_somebody_else.list.receipt", contains(sent.get("receipt_id"))).body("result.structuredContent.sent_by_somebody_else.list.sent_by", contains(MANAGER));
    }

    // --- What a device may send ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/till-code/cashier")
    void aCashierCannotLearnTheCodeOfAnotherDevice() {
        String t = "till-code";
        cafe(t);
        stored(t, "PosRegister", "K1", "{\"device\":\"till-1\"}");   // bound before there were fingerprints
        TenantContext.run(t, () -> store.update("PosRegister", "K2", Map.of("device", "till-2")).orElseThrow());
        get(t, "PosRegister/K2").statusCode(200).body("data.device", equalTo(fingerprint("till-2")));
        for (String guess : List.of(fingerprint("till-2"), "till-1", "")) {
            post(t, "PosShift", Map.of("register", "K2", "device", guess, "opening_cash", 0)).statusCode(422);
        }
        opened(t, "K2", "till-2").then().body("data.device", equalTo(fingerprint("till-2")));
        opened(t, "K1", "till-1").then().body("data.device", equalTo(fingerprint("till-1")));
        get(t, "PosRegister/K1").statusCode(200).body("data.device", equalTo(fingerprint("till-1")));

        // Saving a register does not change what it is bound to, and a fingerprint is not taken for a code
        signIn(t, MANAGER, "store-manager");
        put(t, "PosRegister/K1", Map.of("title", "Bar", "device", fingerprint("till-1"))).statusCode(200).body("data.device", equalTo(fingerprint("till-1")));
        put(t, "PosRegister/K1", Map.of("device", fingerprint("till-2"))).statusCode(200).body("data.device", equalTo(fingerprint(fingerprint("till-2"))));
        Map<String, Object> free = new HashMap<>();
        free.put("device", null);
        put(t, "PosRegister/K1", free).statusCode(200).body("data.device", nullValue());
    }

    @Test
    @TestSecurity(user = MANAGER, roles = "/tenants/till-texts/store-manager")
    void textsOfADeviceHaveALimitFarAboveWhatATillSends() {
        String t = "till-texts";
        cafe(t);
        put(t, "PosRegister/K1", Map.of("device", "x".repeat(101))).statusCode(422).body("details.code", contains("pos.text.too-long"));
        String device = "x".repeat(100);
        bind(t, "K1", device);
        post(t, "PosShift", Map.of("register", "K1", "device", device + "x", "opening_cash", 0)).statusCode(422).body("details.code", hasItem("pos.text.too-long"));
        Response shift = opened(t, "K1", device);
        String book = book(t);
        Map<String, Integer> most = Map.of("options", 2_000, "promotion", 200, "original_line", 100);
        most.forEach((field, max) -> {
            Map<String, Object> sale = water(shift, 1, book, 10_000, 8);
            Map<String, Object> line = new HashMap<>((Map<String, Object>) ((List<?>) sale.get("lines")).getFirst());
            line.put(field, "x".repeat(max + 1));
            sale.put("lines", List.of(line));
            send(t, sale).statusCode(422).body("details.code", hasItem("pos.text.too-long")).body("details.field", hasItem("lines[0]." + field)).body("details.message", hasItem(endsWith("has at most " + max + " characters")));
            if (field.equals("original_line")) return;   // not in a sale
            line.put(field, "x".repeat(max));
            sale.put("receipt_number", receipt(shift, most.size() + max).get("receipt_number"));
            send(t, sale).statusCode(201);
        });
        Map<String, Object> sale = water(shift, 1, "x".repeat(101), 10_000, 8);
        send(t, sale).statusCode(422).body("details.code", contains("pos.text.too-long")).body("details.field", contains("price_book"));
        sale.put("price_book", "x".repeat(100));
        send(t, sale).statusCode(201).body("data.price_check", equalTo("UnknownBook"));
    }

    @Test
    @TestSecurity(user = MANAGER, roles = "/tenants/till-payments/store-manager")
    void aReceiptHasAtMostFiftyPayments() {
        String t = "till-payments";
        cafe(t);
        bind(t, "K1", "till-1");
        Response shift = opened(t, "K1", "till-1");
        Map<String, Object> sale = water(shift, 1, book(t), 10_000, 8);
        List<Map<String, Object>> paid = new ArrayList<>(Collections.nCopies(50, Map.of("method", "Cash", "amount", 196)));   // 9,800
        paid.add(Map.of("method", "Cash", "amount", 200));
        sale.put("payments", paid);
        send(t, sale).statusCode(422).body("details.code", contains("pos.payment.too-many")).body("details.field", contains("payments"));
        paid.set(0, Map.of("method", "Cash", "amount", 396));
        paid.removeLast();
        send(t, sale).statusCode(201).body("data.payments.size()", equalTo(50));

        String line = get(t, "PosSale/" + sale.get("receipt_id")).extract().path("data.lines[0].row_id");
        Map<String, Object> back = back(receipt(shift, 2), (String) sale.get("receipt_id"), line, 1);
        back.put("payments", Collections.nCopies(51, Map.of("method", "Cash", "amount", 1)));
        send(t, back).statusCode(422).body("details.code", contains("pos.payment.too-many"));
    }

    // --- The sales of a cashier who does not come back ---

    @Test
    @TestSecurity(user = AN, roles = "/tenants/till-gone/cashier")
    void aManagerSendsWhatACashierSold() {
        String t = "till-gone";
        cafe(t);
        TenantContext.run(t, () -> store.update("PosRegister", "K1", Map.of("device", "till-1")));
        TenantContext.run(t, () -> store.update("PosRegister", "K2", Map.of("device", "till-2")));
        String book = book(t);
        Response shift = opened(t, "K1", "till-1");
        String url = "/api/doc/PosSale/";
        Map<String, Object> arrived = sale(shift, 1, book, CASH);
        send(t, arrived).statusCode(201);

        signIn(t, BINH, "cashier");
        Map<String, Object> open = sale(shift, 2, book, VIETQR);
        send(t, open).statusCode(422).body("details.code", contains("pos.sale.not-your-shift"));
        send(t, arrived).statusCode(404).body("code", equalTo("doc.not-found"));   // the key says that it was used, and not for what

        signIn(t, MANAGER, "store-manager");
        send(t, arrived).statusCode(200).header("Idempotent-Replay", equalTo("true")).body("name", equalTo(arrived.get("receipt_id"))).body("data.sent_by", nullValue());   // it is there
        in(t).body(text(arrived)).post("/api/doc/PosSale?submit=true").then().statusCode(422).body("details.code", contains("doc.already-exists"));   // also when the key is forgotten
        Map<String, Object> claimed = new HashMap<>(sale(shift, 9, book, CASH));
        claimed.put("sent_by", AN);
        send(t, claimed).statusCode(422).body("details.code", contains("doctype.field.read-only"));
        send(t, open).statusCode(201).body("owner", equalTo(AN)).body("data.cashier", equalTo(AN)).body("data.sent_by", equalTo(MANAGER)).body("data.payments[0].confirmed_by", equalTo(AN));
        Map<String, Object> own = sale(opened(t, "K2", "till-2"), 1, book, CASH);
        send(t, own).statusCode(201).body("owner", equalTo(MANAGER)).body("data.cashier", equalTo(MANAGER)).body("data.sent_by", nullValue());

        // A draft that a manager wrote stays theirs when somebody else submits it
        Map<String, Object> draft = sale(shift, 3, book, CASH);
        post(t, "PosSale", draft).statusCode(201).body("data.sent_by", equalTo(MANAGER));
        signIn(t, AN, "cashier");
        in(t).post(url + draft.get("receipt_id") + "/submit").then().statusCode(200).body("data.sent_by", equalTo(MANAGER)).body("data.submitted_by", equalTo(AN));

        // The cashier's own device comes back and sends the same
        send(t, open).statusCode(200).header("Idempotent-Replay", equalTo("true"));
        in(t).queryParam("docstatus", 1).get("/api/doc/PosSale").then().statusCode(200).body("name", containsInAnyOrder(arrived.get("receipt_id"), open.get("receipt_id"), draft.get("receipt_id")))
                .body("data.sent_by", containsInAnyOrder(null, MANAGER, MANAGER));

        // After the shift was closed by a manager, who counted again
        put(t, "PosShift/" + shift.path("name"), Map.of("counted_cash", 700_000)).statusCode(200).body("data.counted_by", equalTo(AN)).body("data.first_counted_by", equalTo(AN));
        signIn(t, MANAGER, "store-manager");
        put(t, "PosShift/" + shift.path("name"), Map.of("counted_cash", 740_000)).statusCode(200).body("data.counted_by", equalTo(MANAGER)).body("data.first_counted_by", equalTo(AN))
                .body("data.first_count", equalTo(700_000));
        put(t, "PosShift/" + shift.path("name"), Map.of("counted_cash", 740_000)).statusCode(200).body("data.counts", equalTo(2));   // the same count
        signIn(t, "u-manager-2", "store-manager");
        put(t, "PosShift/" + shift.path("name"), Map.of("counted_cash", 740_000)).statusCode(200).body("data.counts", equalTo(3)).body("data.counted_by", equalTo("u-manager-2"))
                .body("data.first_counted_by", equalTo(AN));   // the same amount, counted by somebody else
        signIn(t, MANAGER, "store-manager");
        in(t).post("/api/doc/PosShift/" + shift.path("name") + "/submit").then().statusCode(200).body("data.sales_count", equalTo(3)).body("data.cash_difference", equalTo(0));
        Map<String, Object> last = sale(shift, 4, book, CASH);
        send(t, last).statusCode(422).body("details.code", contains("pos.shift.closed"));
        send(t, late(last)).statusCode(201).body("owner", equalTo(AN)).body("data.cashier", equalTo(AN)).body("data.sent_by", equalTo(MANAGER)).body("data.late", equalTo(true));
        signIn(t, BINH, "cashier");
        send(t, late(sale(shift, 5, book, CASH))).statusCode(422).body("details.code", contains("pos.sale.not-your-shift"));
        get(t, "PosSale").statusCode(200).body("$", empty());
        assertEquals("95", TenantContext.call(t, () -> stock.balance("WATER", "W1").qty().stripTrailingZeros().toPlainString()));   // five sales of one bottle each
    }

    @Test
    @TestSecurity(user = MANAGER, roles = "/tenants/till-drafts/store-manager")
    void aReceiptNamesWhoWroteItAndADraftWithMoneyIsCounted() {
        String t = "till-drafts";
        cafe(t);
        TenantContext.run(t, () -> store.update("PosRegister", "K1", Map.of("device", "till-1")));
        String book = book(t);
        signIn(t, AN, "cashier");
        Response shift = opened(t, "K1", "till-1");
        Map<String, Object> theirs = sale(shift, 1, book, CASH);
        post(t, "PosSale", theirs).statusCode(201).body("data.sent_by", nullValue());

        signIn(t, "u-manager-2", "store-manager");
        in(t).post("/api/doc/PosSale/" + theirs.get("receipt_id") + "/submit").then().statusCode(200).body("data.sent_by", equalTo("u-manager-2")).body("data.submitted_by", equalTo("u-manager-2"));
        signIn(t, MANAGER, "store-manager");
        Map<String, Object> written = sale(shift, 2, book, CASH);
        post(t, "PosSale", written).statusCode(201).body("data.sent_by", equalTo(MANAGER));
        signIn(t, "u-manager-2", "store-manager");
        in(t).post("/api/doc/PosSale/" + written.get("receipt_id") + "/submit").then().statusCode(200).body("data.sent_by", equalTo(MANAGER)).body("data.submitted_by", equalTo("u-manager-2"));
        Map<String, Object> alone = sale(shift, 3, book, CASH);
        send(t, alone).statusCode(201).body("data.sent_by", equalTo("u-manager-2")).body("data.submitted_by", nullValue());
        String water = get(t, "PosSale/" + theirs.get("receipt_id")).extract().path("data.lines[1].row_id");

        // Two returns that nobody submitted, of which one says that money was given back; and a sale of a kind that the tenant added
        post(t, "PosSale", back(receipt(shift, 4), (String) theirs.get("receipt_id"), water, 1)).statusCode(201);
        Map<String, Object> paid = back(receipt(shift, 5), (String) theirs.get("receipt_id"), water, 1);
        paid.put("payments", List.of(Map.of("method", "Cash", "amount", 10_000)));
        post(t, "PosSale", paid).statusCode(201);
        signIn(t, "u-admin", "admin");
        given().header("X-Astra-Tenant", t).contentType("text/plain").body("fields: { modify: [ { name: kind, options: [Sale, Return, Staff] } ] }").put("/api/overlay/PosSale").then().statusCode(200);
        signIn(t, "u-manager-2", "store-manager");
        Map<String, Object> staff = sale(shift, 6, book, CASH);
        staff.putAll(Map.of("kind", "Staff", "payments", List.of()));
        post(t, "PosSale", staff).statusCode(201);
        put(t, "PosShift/" + shift.path("name"), Map.of("counted_cash", 860_000)).statusCode(200);
        in(t).post("/api/doc/PosShift/" + shift.path("name") + "/submit").then().statusCode(200).body("data.drafts", equalTo(2)).body("data.needs_review", equalTo(true))
                .body("data.cash_difference", equalTo(0));
    }

    @Test
    void withoutARequestOnlyTheCashierOfTheShiftSells() {
        String t = "till-job";
        cafe(t);
        TenantContext.run(t, () -> {
            store.update("PosRegister", "K1", Map.of("device", "till-1"));
            String shift = store.insert("PosShift", Map.of("register", "K1", "device", "till-1", "opening_cash", 0), AN).name();
            Map<String, Object> r = new LinkedHashMap<>(Map.of("receipt_id", id(), "shift", shift, "device_time", clock.now().toOffsetDateTime().toString(), "clock_offset", 0,
                    "receipt_number", "K1-" + clock.today().format(DateTimeFormatter.ofPattern("yyMMdd")) + "-0001", "total", 10_000,
                    "lines", List.of(Map.of("item", "WATER", "quantity", 1, "unit_price", 10_000, "discount", 0, "net", 10_000, "tax_rate", 8, "tax", 741)),
                    "payments", List.of(Map.of("method", "Cash", "amount", 10_000))));
            DocValidationException refused = assertThrows(DocValidationException.class, () -> store.insert("PosSale", r, MANAGER));
            assertEquals("pos.sale.not-your-shift", refused.messages().getFirst().code());
            assertEquals(AN, store.insert("PosSale", r, AN).owner());
        });
    }

    // --- The bank account ---

    @Test
    @TestSecurity(user = BOOKS, roles = "/tenants/till-bank/accountant")
    void whoeverChangesTheBankAccountIsRemembered() {
        String t = "till-bank";
        cafe(t);
        Map<String, Object> good = Map.of("bank_bin", "970436", "account_number", "0011001100", "holder", "CAFE");
        for (String[] c : new String[][] {{"bank_bin", "97043", "pos.bank.bin-invalid"}, {"bank_bin", "97043x", "pos.bank.bin-invalid"}, {"account_number", "12 34", "pos.bank.account-invalid"},
                {"account_number", "1".repeat(20), "pos.bank.account-invalid"}, {"holder", " ", "doctype.field.required"}}) {
            Map<String, Object> bad = new HashMap<>(good);
            bad.put(c[0], c[1]);
            post(t, "PosBankAccount", bad).statusCode(422).body("details.code", contains(c[2])).body("details.field", contains(c[0]));
        }
        post(t, "PosBankAccount", good).statusCode(201).body("data.active", equalTo(true));
        post(t, "PosBankAccount", good).statusCode(422).body("details.code", contains("doc.already-exists"));
        Map<String, Object> ofStore = new HashMap<>(good);
        ofStore.put("store", "S1");
        post(t, "PosBankAccount", ofStore).statusCode(201).body("name", equalTo("store-S1"));
        put(t, "PosBankAccount/all-stores", Map.of("store", "S1")).statusCode(422).body("details.code", contains("pos.bank.store-fixed"));
        put(t, "PosBankAccount/all-stores", Map.of("holder", "CAFE")).statusCode(200);   // nothing changed
        put(t, "PosBankAccount/all-stores", Map.of("account_number", "9 9")).statusCode(422);   // refused, so there is nothing to remember

        signIn(t, "u-admin", "admin");
        put(t, "PosBankAccount/all-stores", Map.of("account_number", "9999")).statusCode(200);
        String change = get(t, CHANGES).statusCode(200).body("data.changed_by", contains("u-admin", BOOKS)).body("data.account_number", contains("9999", "0011001100"))
                .body("data.active", contains(true, true)).body("[0].data.changed_at", notNullValue()).extract().path("[1].name");

        // Nobody writes, changes or removes a change
        Map<String, Object> made = new HashMap<>(good);
        made.putAll(Map.of("account", "all-stores", "changed_by", BOOKS, "changed_at", "2026-01-01T00:00:00Z", "active", true));
        String one = "PosBankAccountChange/" + change;
        for (String role : List.of("admin", "accountant", "store-manager")) {
            signIn(t, "u-" + role, role);
            get(t, one).statusCode(200);
            post(t, "PosBankAccountChange", made).statusCode(403);
            put(t, one, Map.of("changed_by", "nobody")).statusCode(403);
            assertEquals(405, in(t).delete("/api/doc/" + one).statusCode());
            for (String step : List.of("submit", "cancel", "amend")) assertTrue(Set.of(403, 422).contains(in(t).post("/api/doc/" + one + "/" + step).statusCode()));
        }
        TenantContext.run(t, () -> {   // nor does other code of the server
            assertThrows(DocValidationException.class, () -> store.insert("PosBankAccountChange", made, "job"));
            assertThrows(DocValidationException.class, () -> store.update("PosBankAccountChange", change, Map.of("changed_by", "nobody")));
            for (String field : List.of("account", "changed_at", "changed_by", "bank_bin", "account_number", "holder", "active")) {
                assertThrows(DocValidationException.class, () -> store.updateSystemFields("PosBankAccountChange", change, 1, Map.of(field, "1")));
            }
        });
        get(t, CHANGES).body("size()", equalTo(2)).body("[1].data.changed_by", equalTo(BOOKS));

        // However often it was changed, it can be corrected and switched off
        TenantContext.run(t, () -> { for (int i = 0; i < 501; i++) store.update("PosBankAccount", "all-stores", Map.of("holder", "CAFE " + i)); });
        signIn(t, "u-admin", "admin");
        put(t, "PosBankAccount/all-stores", Map.of("account_number", "0011001100", "active", false)).statusCode(200).body("data.active", equalTo(false));
        assertEquals(504, TenantContext.call(t, () -> store.find("PosBankAccountChange", Map.of("account", "all-stores"), 1_000).size()));

        for (String role : List.of("store-manager", "cashier")) {
            signIn(t, "u-" + role, role);
            get(t, "PosBankAccount/all-stores").statusCode(200).body("data.keySet()", containsInAnyOrder("account_id", "bank_bin", "account_number", "holder", "active"));
            post(t, "PosBankAccount", good).statusCode(403);
            put(t, "PosBankAccount/all-stores", Map.of("account_number", "1")).statusCode(403);
        }
        get(t, CHANGES).statusCode(403);   // the cashier
        get(t, one).statusCode(403);
        signIn(t, "u-bot", "release-bot");
        get(t, "PosBankAccount").statusCode(403);
        get(t, "PosBankAccount/all-stores").statusCode(403);
        get(t, CHANGES).statusCode(403);
        post(t, "PosBankAccount", good).statusCode(403);
        in(t).header("Accept", "application/json, text/event-stream").body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"list_doctypes\",\"arguments\":{}}}")
                .post("/mcp").then().statusCode(200).body("result.structuredContent.items.name", not(hasItem("PosBankAccount"))).body("result.structuredContent.items.name", not(hasItem("PosBankAccountChange")));
    }
}
