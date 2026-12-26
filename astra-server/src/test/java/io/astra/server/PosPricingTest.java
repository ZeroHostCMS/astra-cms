package io.astra.server;

import io.astra.apps.pos.Cart;
import io.astra.apps.pos.PriceBook;
import io.astra.apps.pos.PriceBookException;
import io.astra.apps.pos.PriceBooks;
import io.astra.apps.pos.Priced;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.stock.Consumption;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Modifiers, promotions and the price books that tills work with: who may write them, and that a version never changes. */
@QuarkusTest
class PosPricingTest {

    @Inject DocumentStore store;
    @Inject TenantTransactions tx;
    @Inject PriceBooks books;
    @Inject Consumption consumption;
    @Inject BusinessClock clock;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private static ValidatableResponse post(String tenant, String doctype, String body) {
        return in(tenant).body(body).post("/api/doc/" + doctype).then();
    }

    private static ValidatableResponse mcp(String tenant, String method, String params) {
        return in(tenant).header("Accept", "application/json, text/event-stream")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}").post("/mcp").then().statusCode(200);
    }

    private static ValidatableResponse tool(String tenant, String tool, String arguments) {
        return mcp(tenant, "tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}");
    }

    /** Asks for the current price book as a till does and gives its version, whether it is a new one or not. */
    private static String current(String tenant) {
        var answer = in(tenant).body("{}").post("/api/doc/PosPriceBook");
        if (answer.statusCode() == 409) return answer.then().body("code", equalTo("pos.price-book.unchanged")).extract().path("params.version");
        return answer.then().statusCode(201).extract().path("name");
    }

    /** The same without a request, inside a tenant. */
    private String make() {
        try {
            return store.insert("PosPriceBook", Map.of(), "fixture").name();
        } catch (LocalizedException e) {
            assertEquals("pos.price-book.unchanged", e.localized().code());
            return e.localized().params().get("version").toString();
        }
    }

    /** A menu written through the kernel without a caller's permissions. */
    private void cafe(String tenant) {
        TenantContext.run(tenant, () -> {
            for (String unit : List.of("L", "ML", "KG", "G")) store.insert("UoM", Map.of("code", unit, "title", unit, "allow_fractions", true), "fixture");
            store.insert("UoM", Map.of("code", "CUP", "title", "Cup"), "fixture");
            store.insert("ItemGroup", Map.of("code", "COFFEE", "title", "Cà phê", "sort_order", 2), "fixture");
            store.insert("ItemGroup", Map.of("code", "BAKERY", "title", "Bánh", "sort_order", 1), "fixture");
            store.insert("TaxCategory", Map.of("code", "VAT8", "receipt_label", "VAT 8%", "rate_percent", 8.0), "fixture");
            store.insert("TaxCategory", Map.of("code", "VAT5", "receipt_label", "VAT 5%", "rate_percent", 5), "fixture");
            store.insert("Company", Map.of("legal_name", "Cafe", "tax_code", "0100000000", "address", "Hà Nội", "tax_method", "Deduction"), "fixture");
            for (String code : List.of("S1", "S2")) store.insert("Store", Map.of("code", code, "title", code, "address", code), "fixture");
            stocked("MILK", "L", "ML");
            stocked("SUGAR", "KG", "G");
            sold("LATTE", "COFFEE", 45000);
            sold("CROISSANT", "BAKERY", 25000);
        });
    }

    private void stocked(String code, String unit, String small) {
        store.insert("Item", Map.of("code", code, "title", code, "group", "COFFEE", "stock_unit", unit, "stocked", true, "units", List.of(Map.of("unit", small, "factor", 0.001))), "fixture");
    }

    private void sold(String code, String group, int price) {
        store.insert("Item", Map.of("code", code, "title", code, "group", group, "stock_unit", "CUP", "sellable", true, "sale_price", price, "tax_category", "VAT8"), "fixture");
    }

    /** Sizes and sugar levels of coffee. */
    private void modifiers() {
        store.insert("ModifierGroup", Map.of("code", "SIZE", "title", "Cỡ", "min_choices", 1, "applies_to", List.of(Map.of("group", "COFFEE")),
                "options", List.of(Map.of("code", "M", "title", "Vừa"), Map.of("code", "L", "title", "Lớn", "price_change", 10000, "size", "L"))), "fixture");
        store.insert("ModifierGroup", Map.of("code", "SUGAR", "title", "Đường", "sort_order", -1, "applies_to", List.of(Map.of("item", "LATTE")),
                "options", List.of(Map.of("code", "NONE", "title", "Không đường"), Map.of("code", "MILKY", "title", "Thêm sữa", "price_change", 5000)),
                "effects", List.of(Map.of("option", "NONE", "item", "SUGAR", "share", 0), Map.of("option", "MILKY", "item", "MILK", "quantity", 50, "unit", "ML"))), "fixture");
    }

    private Map<String, Object> offer(Map<String, Object> more) {
        Map<String, Object> out = new HashMap<>(Map.of("title", "Offer", "kind", "PercentOff", "percent", 10, "start_date", clock.today().toString()));
        out.putAll(more);
        return out;
    }

    private String submitted(Map<String, Object> promotion) {
        return store.submit("PosPromotion", store.insert("PosPromotion", promotion, "fixture").name()).orElseThrow().name();
    }

    private Priced price(String version, String... options) {
        PriceBook book = books.version(version).orElseThrow();
        assertEquals(version, book.version());
        return book.price(new Cart("S1", clock.now().toLocalDateTime(), List.of(new Cart.Line("r1", "LATTE", 1, List.of(options)))));
    }

    private List<String> promotions(String version) {
        Object content = store.get("PosPriceBook", version).orElseThrow().get("content");
        return ((List<?>) ((Map<?, ?>) content).get("promotions")).stream().map(p -> ((Map<?, ?>) p).get("name").toString()).toList();
    }

    private static String percentOff(String more) {
        return "{\"title\":\"Happy hour\",\"kind\":\"PercentOff\",\"percent\":10,\"start_date\":\"2026-12-01\"" + more + "}";
    }

    // --- Modifiers ---

    private static String group(String code, String more, String options) {
        return "{\"code\":\"" + code + "\",\"title\":\"Size\",\"applies_to\":[{\"group\":\"COFFEE\"}],\"options\":[" + options + "]" + more + "}";
    }

    private static void refusedGroup(String body, String code, String field) {
        post("pos-group", "ModifierGroup", body).statusCode(422).body("details.code", contains(code)).body("details.field", contains(field));
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/pos-group/store-manager")
    void aModifierGroupIsCheckedBeforeATillSeesIt() {
        cafe("pos-group");
        String m = "{\"code\":\"M\",\"title\":\"Medium\"}";
        String l = "{\"code\":\"L\",\"title\":\"Large\",\"price_change\":10000,\"size\":\"L\"}";
        refusedGroup(group("A:B", "", m), "pos.modifier.code-invalid", "code");
        refusedGroup(group("A", "", "{\"code\":\"Lớn\",\"title\":\"L\"}"), "pos.modifier.code-invalid", "options[0].code");
        refusedGroup(group("A", "", m + ",{\"code\":\"m\",\"title\":\"M\"}"), "pos.modifier.option-repeated", "options[1].code");
        refusedGroup(group("A", ",\"min_choices\":2", m + "," + l), "pos.modifier.choices-invalid", "min_choices");
        refusedGroup(group("A", ",\"max_choices\":0", m), "pos.modifier.choices-invalid", "min_choices");
        refusedGroup(group("A", ",\"max_choices\":2", m + "," + l), "pos.modifier.one-size", "max_choices");
        refusedGroup(group("A", ",\"min_choices\":1", m.replace("}", ",\"active\":false}")), "pos.modifier.options-too-few", "options");
        refusedGroup(group("A", "", m).replace("{\"group\":\"COFFEE\"}", "{\"group\":\"COFFEE\",\"item\":\"LATTE\"}"), "pos.menu.item-or-group", "applies_to[0].item");
        refusedGroup(group("A", "", m).replace("{\"group\":\"COFFEE\"}", "{}"), "pos.menu.item-or-group", "applies_to[0].item");
        refusedGroup(group("A", "", m).replace("{\"group\":\"COFFEE\"}", "{\"group\":\"COFFEE\"},{\"group\":\"COFFEE\"}"), "pos.menu.repeated", "applies_to[1].group");
        refusedGroup(group("A", "", m).replace("[{\"group\":\"COFFEE\"}]", "[]"), "doctype.field.required", "applies_to");
        Map<String, List<String>> effects = Map.of(
                "{\"option\":\"X\",\"item\":\"MILK\",\"share\":0}", List.of("pos.modifier.effect-option-unknown", "effects[0].option"),
                "{\"option\":\"M\",\"item\":\"MILK\"}", List.of("pos.modifier.effect-incomplete", "effects[0].quantity"),
                "{\"option\":\"M\",\"item\":\"MILK\",\"quantity\":5}", List.of("pos.modifier.effect-incomplete", "effects[0].quantity"),
                "{\"option\":\"M\",\"item\":\"MILK\",\"quantity\":5,\"unit\":\"ML\",\"share\":1}", List.of("pos.modifier.effect-incomplete", "effects[0].quantity"),
                "{\"option\":\"M\",\"item\":\"MILK\",\"quantity\":0,\"unit\":\"ML\"}", List.of("pos.modifier.quantity-zero", "effects[0].quantity"),
                "{\"option\":\"M\",\"item\":\"MILK\",\"quantity\":5,\"unit\":\"KG\"}", List.of("pos.modifier.unit-not-listed", "effects[0].unit"),
                "{\"option\":\"M\",\"item\":\"MILK\",\"share\":-0.5}", List.of("pos.modifier.share-negative", "effects[0].share"),
                "{\"option\":\"M\",\"item\":\"MILK\",\"share\":0},{\"option\":\"M\",\"item\":\"MILK\",\"share\":1}", List.of("pos.modifier.effect-repeated", "effects[1].item"));
        effects.forEach((effect, wrong) -> refusedGroup(group("A", ",\"effects\":[" + effect + "]", m), wrong.get(0), wrong.get(1)));
        post("pos-group", "ModifierGroup", group("SIZE", "", m + "," + l)).statusCode(201)
                .body("data.min_choices", equalTo(0)).body("data.max_choices", equalTo(1)).body("data.options[0].price_change", equalTo(0)).body("data.options[1].active", equalTo(true));
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/pos-option/store-manager")
    void anOptionIsTurnedOffAndNotRemoved() {
        cafe("pos-option");
        TenantContext.run("pos-option", this::modifiers);
        String before = current("pos-option");
        in("pos-option").body("{\"options\":[{\"code\":\"M\",\"title\":\"Vừa\"}]}").put("/api/doc/ModifierGroup/SIZE").then().statusCode(422)
                .body("details.code", contains("pos.modifier.option-removed"));
        in("pos-option").body("{\"code\":\"SIZES\"}").put("/api/doc/ModifierGroup/SIZE").then().statusCode(422).body("details.code", contains("pos.modifier.code-fixed"));
        in("pos-option").body("{\"options\":[{\"code\":\"M\",\"title\":\"Vừa\"},{\"code\":\"L\",\"title\":\"Lớn\",\"price_change\":10000,\"size\":\"L\",\"active\":false}]}")
                .put("/api/doc/ModifierGroup/SIZE").then().statusCode(200);
        String after = current("pos-option");
        TenantContext.run("pos-option", () -> {
            assertEquals("pos.cart.option-unknown", assertThrows(PriceBookException.class, () -> price(after, "SIZE:L")).reason().code());
            assertEquals(55000, price(before, "SIZE:L").total());   // sold without a connection in the meantime
            Consumption.Line line = books.version(before).orElseThrow().consumption(new Cart.Line("r1", "LATTE", 1, List.of("SIZE:L")));
            assertEquals("L", line.size());
        });
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/pos-sizes/store-manager")
    void anItemHasSizesFromOneGroupOnly() {
        cafe("pos-sizes");
        TenantContext.run("pos-sizes", this::modifiers);   // SIZE, for coffee
        String tall = "{\"code\":\"TALL\",\"title\":\"Tall\",\"size\":\"T\"}";
        for (String target : List.of("{\"group\":\"COFFEE\"}", "{\"item\":\"LATTE\"}")) {
            post("pos-sizes", "ModifierGroup", group("GLASS", "", tall).replace("{\"group\":\"COFFEE\"}", target)).statusCode(422)
                    .body("details.code", contains("pos.modifier.size-twice")).body("errors[0]", containsString("SIZE"));
        }
        post("pos-sizes", "ModifierGroup", group("GLASS", "", tall.replace(",\"size\":\"T\"", ""))).statusCode(201);
        post("pos-sizes", "ModifierGroup", group("BOX", "", tall).replace("{\"group\":\"COFFEE\"}", "{\"item\":\"CROISSANT\"}")).statusCode(201);
        in("pos-sizes").body("{\"title\":\"Sizes\"}").put("/api/doc/ModifierGroup/SIZE").then().statusCode(200);   // not in its own way

        TenantContext.run("pos-sizes", () -> {   // moved later: no group was saved, so the cart is what is refused
            store.update("Item", "CROISSANT", Map.of("group", "COFFEE"));
            PriceBook book = books.version(make()).orElseThrow();
            Cart.Line both = new Cart.Line("r1", "CROISSANT", 1, List.of("SIZE:L", "BOX:TALL"));
            assertEquals("pos.cart.two-sizes", assertThrows(PriceBookException.class, () -> book.consumption(both)).reason().code());
            assertEquals("L", book.consumption(new Cart.Line("r1", "CROISSANT", 1, List.of("SIZE:L"))).size());
        });
    }

    // --- Promotions ---

    private static void refusedPromotion(String body, String code, String field) {
        post("pos-promo", "PosPromotion", body).statusCode(422).body("details.code", contains(code)).body("details.field", contains(field));
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/pos-promo/store-manager")
    void aPromotionSaysWhatItsKindNeedsAndNothingElse() {
        cafe("pos-promo");
        post("pos-promo", "PosPromotion", percentOff("")).statusCode(201).body("data.priority", equalTo(0)).body("data.monday", equalTo(false));
        String start = "{\"title\":\"T\",\"start_date\":\"2026-12-01\",\"kind\":";
        post("pos-promo", "PosPromotion", start + "\"AmountOff\",\"amount_off\":5000,\"stores\":[{\"store\":\"S1\"}]}").statusCode(201);
        post("pos-promo", "PosPromotion", start + "\"BuyGet\",\"buy_qty\":2,\"get_qty\":1,\"applies_to\":[{\"group\":\"COFFEE\"},{\"item\":\"CROISSANT\"}]}").statusCode(201);
        post("pos-promo", "PosPromotion", start + "\"Combo\",\"combo_price\":59000,\"combo\":[{\"item\":\"LATTE\"},{\"group\":\"BAKERY\"}]}").statusCode(201).body("data.combo[0].qty", equalTo(1));
        refusedPromotion(start + "\"PercentOff\"}", "pos.promotion.field-missing", "percent");
        refusedPromotion(start + "\"Combo\",\"combo_price\":59000}", "pos.promotion.field-missing", "combo");
        refusedPromotion(percentOff(",\"amount_off\":1000"), "pos.promotion.field-unused", "amount_off");
        refusedPromotion(start + "\"Combo\",\"combo_price\":59000,\"combo\":[{\"item\":\"LATTE\",\"qty\":2}],\"applies_to\":[{\"item\":\"LATTE\"}]}", "pos.promotion.field-unused", "applies_to");
        refusedPromotion(start + "\"Combo\",\"combo_price\":59000,\"combo\":[{\"item\":\"LATTE\"}]}", "pos.promotion.combo-too-small", "combo");
        refusedPromotion(start + "\"Combo\",\"combo_price\":59000,\"combo\":[{\"item\":\"LATTE\",\"qty\":0}]}", "pos.promotion.pieces-invalid", "combo[0].qty");
        refusedPromotion(start + "\"AmountOff\",\"amount_off\":0}", "pos.promotion.amount-invalid", "amount_off");
        refusedPromotion(start + "\"BuyGet\",\"buy_qty\":2,\"get_qty\":101}", "pos.promotion.pieces-invalid", "get_qty");
        for (String percent : List.of("0", "-5", "100.5", "12.345")) refusedPromotion(percentOff("").replace("10", percent), "pos.promotion.percent-invalid", "percent");
        for (String priority : List.of("-1", "1001")) refusedPromotion(percentOff(",\"priority\":" + priority), "pos.promotion.priority-invalid", "priority");
        for (String date : List.of("01/12/2026", "2026-02-30", "+12026-12-01")) refusedPromotion(percentOff("").replace("2026-12-01", date), "pos.promotion.date-invalid", "start_date");
        refusedPromotion(percentOff(",\"end_date\":\"2026-11-30\""), "pos.promotion.dates-reversed", "end_date");
        refusedPromotion(percentOff(",\"start_time\":\"14:00\""), "pos.promotion.time-missing", "end_time");
        refusedPromotion(percentOff(",\"start_time\":\"14:00\",\"end_time\":\"24:00\""), "pos.promotion.time-invalid", "end_time");
        refusedPromotion(percentOff(",\"start_time\":\"14:00\",\"end_time\":\"14:00\""), "pos.promotion.times-equal", "end_time");
        refusedPromotion(percentOff(",\"stores\":[{\"store\":\"S1\"},{\"store\":\"S1\"}]"), "pos.menu.repeated", "stores[1].store");
        refusedPromotion(percentOff(",\"applies_to\":[{\"item\":\"NONE\"}]"), "doc.link.not-found", "applies_to[0].item");
        refusedPromotion(percentOff("").replace("PercentOff", "FreeGift"), "doctype.field.not-an-option", "kind");
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/pos-approve/store-manager")
    void aManagerApprovesTheirOwnDraftAndStopsItEarly() {
        cafe("pos-approve");
        String none = current("pos-approve");
        String name = post("pos-approve", "PosPromotion", percentOff("")).statusCode(201).extract().path("name");
        assertEquals(none, current("pos-approve"));   // a draft changes nothing for the tills
        in("pos-approve").post("/api/doc/PosPromotion/" + name + "/submit").then().statusCode(200).body("docstatus", equalTo(1));
        in("pos-approve").body("{\"percent\":90}").put("/api/doc/PosPromotion/" + name).then().statusCode(422).body("details.code", contains("doc.submitted-immutable"));
        String with = current("pos-approve");
        assertNotEquals(none, with);
        in("pos-approve").post("/api/doc/PosPromotion/" + name + "/cancel").then().statusCode(200);
        assertEquals(none, current("pos-approve"));
        TenantContext.run("pos-approve", () -> {
            assertEquals(40500, price(with).total());   // what was sold with it keeps its price
            assertEquals(name, price(with).lines().getFirst().promotion());
            assertEquals(45000, price(none).total());
        });
    }

    @Test
    @TestSecurity(user = "u-bot", roles = "/tenants/pos-bot/release-bot")
    void anAgentProposesAPromotionAndCannotApproveOne() {
        cafe("pos-bot");
        String running = TenantContext.call("pos-bot", () -> submitted(offer(Map.of())));
        String draft = post("pos-bot", "PosPromotion", percentOff("")).statusCode(201).body("docstatus", equalTo(0)).extract().path("name");
        in("pos-bot").body(percentOff("")).post("/api/doc/PosPromotion?submit=true").then().statusCode(403);
        in("pos-bot").post("/api/doc/PosPromotion/" + draft + "/submit").then().statusCode(403).body("code", equalTo("permission.submit"));
        in("pos-bot").body("{\"percent\":50}").put("/api/doc/PosPromotion/" + draft).then().statusCode(403);
        in("pos-bot").body("{\"docstatus\":1}").put("/api/doc/PosPromotion/" + draft).then().statusCode(403);
        in("pos-bot").post("/api/doc/PosPromotion/" + running + "/cancel").then().statusCode(403);
        in("pos-bot").body(percentOff(",\"docstatus\":1")).post("/api/doc/PosPromotion").then().statusCode(422).body("details.code", contains("doctype.field.unknown"));

        tool("pos-bot", "create_document", "{\"doctype\":\"PosPromotion\",\"data\":" + percentOff("") + "}").body("result.isError", equalTo(false))
                .body("result.structuredContent.docstatus", equalTo(0));
        mcp("pos-bot", "tools/list", "{}").body("result.tools.name", hasItem("create_document")).body("result.tools.name", not(hasItem(containsString("submit"))))
                .body("result.tools.name", not(hasItem(containsString("approve"))));
        tool("pos-bot", "submit_document", "{\"doctype\":\"PosPromotion\",\"name\":\"" + draft + "\"}").body("result.isError", equalTo(true));
        TenantContext.run("pos-bot", () -> {
            assertEquals(0, store.get("PosPromotion", draft).orElseThrow().docstatus());
            assertEquals(1, store.get("PosPromotion", running).orElseThrow().docstatus());
            assertEquals(1, store.list("PosPromotion", Map.of("docstatus", "1"), 10, 0).size());
        });
        in("pos-bot").get("/api/doc/ModifierGroup").then().statusCode(403);   // ingredients
        in("pos-bot").body("{}").post("/api/doc/PosPriceBook").then().statusCode(403);
        in("pos-bot").get("/api/doc/PosPriceBook").then().statusCode(200);
    }

    // --- Price books ---

    @Test
    @TestSecurity(user = "u-cashier", roles = "/tenants/pos-till/cashier")
    void aCashierFetchesTheCurrentBook() {
        cafe("pos-till");
        TenantContext.run("pos-till", () -> {
            modifiers();
            store.insert("Item", Map.of("code", "OLD", "title", "Old", "group", "COFFEE", "stock_unit", "CUP", "sellable", true, "active", false, "sale_price", 1, "tax_category", "VAT8"), "fixture");
            store.insert("ItemGroup", Map.of("code", "SUMMER", "title", "Summer", "active", false), "fixture");
            sold("ICE", "SUMMER", 20000);
        });
        String version = in("pos-till").body("{}").post("/api/doc/PosPriceBook").then().statusCode(201)
                .body("data.content.currency", equalTo("VND")).body("data.content.tax_method", equalTo("Deduction"))
                .body("data.content.taxes", hasSize(1)).body("data.content.taxes[0].rate", equalTo("8")).body("data.content.taxes[0].label", equalTo("VAT 8%"))
                .body("data.content.groups.code", contains("BAKERY", "COFFEE")).body("data.content.groups.title", contains("Bánh", "Cà phê"))
                .body("data.content.items.code", contains("CROISSANT", "LATTE")).body("data.content.items.price", contains(25000, 45000))
                .body("data.content.modifiers.code", contains("SUGAR", "SIZE")).body("data.content.modifiers[1].min", equalTo(1))
                .body("data.content.modifiers[1].options.code", contains("SIZE:M", "SIZE:L")).body("data.content.modifiers[1].options.price", contains(0, 10000))
                .extract().path("name");
        in("pos-till").body("{}").post("/api/doc/PosPriceBook").then().statusCode(409).body("code", equalTo("pos.price-book.unchanged")).body("params.version", equalTo(version));
        String text = in("pos-till").get("/api/doc/PosPriceBook/" + version).then().statusCode(200).extract().asString();
        for (String secret : List.of("MILK\"", "effects", "share", "quantity", "size\"", "0100000000")) assertFalse(text.contains(secret), secret);
        in("pos-till").get("/api/doc/PosPriceBook").then().statusCode(200).body("$", hasSize(1));
        in("pos-till").get("/api/doc/ModifierGroup").then().statusCode(403);
        in("pos-till").get("/api/doc/PosPromotion").then().statusCode(403);
        in("pos-till").body(percentOff("")).post("/api/doc/PosPromotion").then().statusCode(403);
    }

    @Test
    @TestSecurity(user = "u-both", roles = {"/tenants/pos-forge/cashier", "/tenants/pos-forge/admin"})
    void nobodyWritesOrChangesABook() {
        cafe("pos-forge");
        for (String body : List.of("{\"content\":{\"items\":[]}}", "{\"digest\":\"cheap\"}")) {
            post("pos-forge", "PosPriceBook", body).statusCode(422).body("details.code", contains("doctype.field.read-only"));
        }
        tool("pos-forge", "create_document", "{\"doctype\":\"PosPriceBook\",\"data\":{\"content\":{}}}").body("result.isError", equalTo(true));
        String version = current("pos-forge");
        in("pos-forge").body("{\"content\":{}}").put("/api/doc/PosPriceBook/" + version).then().statusCode(403);
        in("pos-forge").body("{}").put("/api/doc/PosPriceBook/" + version).then().statusCode(403);
        in("pos-forge").post("/api/doc/PosPriceBook/" + version + "/submit").then().statusCode(422);

        // An overlay may add a field or a default: neither gets into a book.
        in("pos-forge").contentType("text/plain").body("fields: { add: [ { name: note, type: Data } ], modify: [ { name: content, default: '{}' } ] }")
                .put("/api/overlay/PosPriceBook").then().statusCode(200);
        TenantContext.run("pos-forge", () -> store.update("Item", "LATTE", Map.of("sale_price", 46000)));
        post("pos-forge", "PosPriceBook", "{\"note\":\"x\"}").statusCode(201).body("data.note", equalTo(null)).body("data.content.items.price", contains(25000, 46000));
        TenantContext.run("pos-forge", () -> {   // not even app code, by the ordinary way
            assertEquals("pos.price-book.fixed", assertThrows(DocValidationException.class, () -> store.update("PosPriceBook", version, Map.of())).messages().getFirst().code());
            assertEquals(45000, price(version).total());
        });
    }

    @Test
    void aSaleIsPricedAgainWithTheBookOfItsTill() {
        cafe("pos-version");
        TenantContext.run("pos-version", () -> {
            modifiers();
            String first = make();
            Priced sold = price(first, "SIZE:L", "SUGAR:MILKY");
            assertEquals(new Priced(60000, 0, 4444, List.of(new Priced.Line("r1", 60000, 0, 60000, null, new BigDecimal("8"), 4444))), sold);

            store.update("Item", "LATTE", Map.of("sale_price", 49000));
            store.update("TaxCategory", "VAT8", Map.of("rate_percent", 10));
            String second = make();
            assertEquals(new Priced(64000, 0, 5818, List.of(new Priced.Line("r1", 64000, 0, 64000, null, new BigDecimal("10"), 5818))), price(second, "SIZE:L", "SUGAR:MILKY"));
            store.update("Company", "company", Map.of("tax_method", "Direct"));
            assertEquals(new Priced(64000, 0, 0, List.of(new Priced.Line("r1", 64000, 0, 64000, null, null, 0))), price(make(), "SIZE:L", "SUGAR:MILKY"));
            store.update("Item", "LATTE", Map.of("active", false));
            assertEquals("pos.cart.item-unknown", assertThrows(PriceBookException.class, () -> price(make(), "SIZE:L")).reason().code());
            assertEquals(sold, price(first, "SIZE:L", "SUGAR:MILKY"));

            store.update("Item", "LATTE", Map.of("active", true, "sale_price", 45000));
            store.update("TaxCategory", "VAT8", Map.of("rate_percent", 8));
            store.update("Company", "company", Map.of("tax_method", "Deduction"));
            assertEquals(first, make());   // back to the first menu, which is stored already
            assertEquals(4, store.list("PosPriceBook", Map.of(), 10, 0).size());
            assertTrue(books.version("0".repeat(32)).isEmpty());
            assertTrue(books.version(null).isEmpty());
        });
    }

    @Test
    void aRateThatStartsLaterIsInTheBookBeforeItsDay() {
        cafe("pos-later");
        TenantContext.run("pos-later", () -> {
            String before = make();
            assertEquals(Set.of("code", "label", "rate"), tax(before).keySet());
            LocalDate change = clock.today().plusDays(10);
            LocalDate past = clock.today().minusDays(10);
            store.update("TaxCategory", "VAT8", Map.of("later_rates", List.of(
                    Map.of("first_day", change.toString(), "rate_percent", 10.0), Map.of("first_day", past.toString(), "rate_percent", 9))));
            String after = make();
            assertNotEquals(before, after);   // tills fetch it days before
            assertEquals(List.of(Map.of("from", past.toString(), "rate", "9"), Map.of("from", change.toString(), "rate", "10")), tax(after).get("later"));
            assertEquals(after, make());

            PriceBook book = books.version(after).orElseThrow();
            assertEquals(List.of(new BigDecimal("8"), 3333L), vat(book, past.atStartOfDay().minusSeconds(1)));   // a sale of that week that arrives now
            assertEquals(List.of(new BigDecimal("9"), 3716L), vat(book, past.atStartOfDay()));
            assertEquals(List.of(new BigDecimal("9"), 3716L), vat(book, change.atStartOfDay().minusSeconds(1)));
            assertEquals(List.of(new BigDecimal("10"), 4091L), vat(book, change.atStartOfDay()));
            assertEquals(List.of(new BigDecimal("8"), 3333L), vat(books.version(before).orElseThrow(), change.atStartOfDay()));   // a till that never fetched it

            store.update("TaxCategory", "VAT8", Map.of("later_rates", List.of()));
            assertEquals(before, make());
        });
    }

    private Map<?, ?> tax(String version) {
        return (Map<?, ?>) ((List<?>) ((Map<?, ?>) store.get("PosPriceBook", version).orElseThrow().get("content")).get("taxes")).getFirst();
    }

    /** The rate of a latte and the VAT in it; its price is the same on every day. */
    private static List<Object> vat(PriceBook book, LocalDateTime at) {
        Priced priced = book.price(new Cart("S1", at, List.of(new Cart.Line("r1", "LATTE", 1, List.of()))));
        assertEquals(45000, priced.total());
        return List.of(priced.lines().getFirst().taxRate(), priced.tax());
    }

    @Test
    void aBookForOtherRulesIsNeverPricedWithTheseOnes() {
        cafe("pos-rules");
        TenantContext.run("pos-rules", () -> {
            String version = make();
            Map<Object, Object> content = new HashMap<>((Map<?, ?>) store.get("PosPriceBook", version).orElseThrow().get("content"));
            assertEquals(1, content.get("rules"));
            for (Object rules : new Object[] {2, null}) {
                content.put("rules", rules);
                store.updateSystemFields("PosPriceBook", version, store.get("PosPriceBook", version).orElseThrow().version(), Map.of("content", content)).orElseThrow();
                assertEquals("pos.price-book.rules-unknown", assertThrows(PriceBookException.class, () -> price(version)).reason().code());
                assertEquals("pos.price-book.rules-unknown", assertThrows(PriceBookException.class,
                        () -> books.version(version).orElseThrow().consumption(new Cart.Line("r1", "LATTE", 1, List.of()))).reason().code());
            }
        });
    }

    @Test
    void aBookHoldsWhatRunsNowOrLater() {
        cafe("pos-dates");
        TenantContext.run("pos-dates", () -> {
            LocalDate today = clock.today();
            String later = submitted(offer(Map.of("percent", 50, "start_date", today.plusDays(30).toString(), "friday", true, "stores", List.of(Map.of("store", "S2")))));
            String lastNight = submitted(offer(Map.of("start_date", today.minusDays(9).toString(), "end_date", today.minusDays(1).toString(), "start_time", "22:00", "end_time", "02:00")));
            String over = submitted(offer(Map.of("start_date", today.minusDays(9).toString(), "end_date", today.minusDays(2).toString())));
            String urgent = submitted(offer(Map.of("priority", 5, "applies_to", List.of(Map.of("item", "CROISSANT")))));
            String draft = store.insert("PosPromotion", offer(Map.of()), "fixture").name();
            String version = make();
            assertEquals(List.of(urgent, later, lastNight), promotions(version));   // the highest priority first, then by name
            assertFalse(promotions(version).contains(over) || promotions(version).contains(draft));

            LocalDate friday = today.plusDays(30);
            while (friday.getDayOfWeek().getValue() != 5) friday = friday.plusDays(1);
            PriceBook book = books.version(version).orElseThrow();
            List<Cart.Line> latte = List.of(new Cart.Line("r1", "LATTE", 1, List.of()));
            assertEquals(22500, book.price(new Cart("S2", friday.atTime(10, 0), latte)).total());
            assertEquals(45000, book.price(new Cart("S1", friday.atTime(10, 0), latte)).total());
            assertEquals(45000, book.price(new Cart("S2", friday.plusDays(1).atTime(10, 0), latte)).total());
            assertEquals(40500, book.price(new Cart("S1", today.atTime(1, 59), latte)).total());
            assertEquals(45000, book.price(new Cart("S1", today.atTime(2, 0), latte)).total());
        });
    }

    @Test
    void aComboTakesNamedItemsBeforeGroups() {
        cafe("pos-combo");
        TenantContext.run("pos-combo", () -> {
            sold("MOCHA", "COFFEE", 40000);
            submitted(new HashMap<>(Map.of("title", "Two", "kind", "Combo", "combo_price", 70000, "start_date", clock.today().toString(),
                    "combo", List.of(Map.of("group", "COFFEE"), Map.of("item", "LATTE")))));
            Priced priced = books.version(make()).orElseThrow().price(new Cart("S1", clock.now().toLocalDateTime(),
                    List.of(new Cart.Line("a", "LATTE", 1, List.of()), new Cart.Line("b", "MOCHA", 1, List.of()))));
            assertEquals(70000, priced.total());
        });
    }

    @Test
    void whatIsChosenAtTheTillLeavesTheStock() {
        cafe("pos-stock");
        TenantContext.run("pos-stock", () -> {
            modifiers();
            for (String size : List.of("", "L")) {
                store.submit("Recipe", store.insert("Recipe", Map.of("item", "LATTE", "size", size, "ingredients", List.of(
                        Map.of("item", "MILK", "quantity", size.isEmpty() ? 200 : 300, "unit", "ML"), Map.of("item", "SUGAR", "quantity", 10, "unit", "G"))), "fixture").name());
            }
            PriceBook book = books.version(make()).orElseThrow();
            assertEquals(Map.of("MILK", "0.600000", "SUGAR", "0.020000"), uses(book.consumption(new Cart.Line("r1", "LATTE", 2, List.of("SIZE:L")))));
            assertEquals(Map.of("MILK", "0.200000"), uses(book.consumption(new Cart.Line("r1", "LATTE", 1, List.of("SIZE:M", "SUGAR:NONE")))));
            assertEquals(Map.of("MILK", "0.250000", "SUGAR", "0.010000"), uses(book.consumption(new Cart.Line("r1", "LATTE", 1, List.of("SIZE:M", "SUGAR:MILKY")))));
        });
    }

    private Map<String, String> uses(Consumption.Line line) {
        Consumption.Result result = consumption.of(List.of(line));
        assertEquals(List.of(), result.gaps());
        Map<String, String> out = new TreeMap<>();
        result.uses().forEach(u -> out.put(u.item(), u.qty().toPlainString()));
        return out;
    }

    @Test
    void withoutACompanyThereIsNoBook() {
        TenantContext.run("pos-empty", () ->
                assertEquals("pos.price-book.no-company", assertThrows(DocValidationException.class, () -> store.insert("PosPriceBook", Map.of(), "fixture")).messages().getFirst().code()));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = {"/tenants/pos-iso-a/admin", "/tenants/pos-iso-b/admin"})
    void booksAndPromotionsStayInsideTheirTenant() {
        cafe("pos-iso-a");
        cafe("pos-iso-b");
        String same = current("pos-iso-a");
        assertEquals(same, current("pos-iso-b"));   // equal menus have equal names, and still two documents
        String promotion = post("pos-iso-a", "PosPromotion", percentOff("")).statusCode(201).extract().path("name");
        in("pos-iso-a").post("/api/doc/PosPromotion/" + promotion + "/submit").then().statusCode(200);
        TenantContext.run("pos-iso-a", this::modifiers);
        String own = current("pos-iso-a");
        assertEquals(same, current("pos-iso-b"));
        in("pos-iso-b").get("/api/doc/PosPriceBook/" + own).then().statusCode(404);
        in("pos-iso-b").get("/api/doc/PosPriceBook").then().statusCode(200).body("name", contains(same));
        in("pos-iso-b").get("/api/doc/PosPromotion").then().statusCode(200).body("$", hasSize(0));
        in("pos-iso-b").get("/api/doc/ModifierGroup/SIZE").then().statusCode(404);
        TenantContext.run("pos-iso-b", () -> assertTrue(books.version(own).isEmpty()));
        TenantContext.run("pos-iso-a", () -> assertTrue(books.version(own).isPresent()));
    }

    // --- At the same moment ---

    /** Runs {@code second} while the transaction of {@code first} is still open. */
    private List<String> overlapping(String tenant, Callable<String> first, Callable<String> second) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> one = threads.submit(() -> TenantContext.call(tenant, () -> tx.inTenantTx(conn -> {
                String result = first.call();
                done.countDown();
                awaitWaiter(conn);   // not committed yet: the other one cannot see it
                return result;
            })));
            Future<String> other = threads.submit(() -> TenantContext.call(tenant, () -> {
                try {
                    assertTrue(done.await(30, TimeUnit.SECONDS));
                    return second.call();
                } catch (DocValidationException refused) {
                    return refused.messages().getFirst().code();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
            return List.of(one.get(), other.get());
        }
    }

    /** Returns once somebody waits for a lock, or after three seconds when nobody has to. */
    private static void awaitWaiter(Connection conn) throws Exception {
        for (int i = 0; i < 60; i++) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM pg_locks WHERE NOT granted"); ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getLong(1) > 0) return;
            }
            Thread.sleep(50);
        }
    }

    @Test
    void twoTillsThatAskAtOnceGetOneBook() throws Exception {
        cafe("pos-race");
        List<String> versions = overlapping("pos-race", this::make, this::make);
        assertEquals(versions.get(0), versions.get(1));
        TenantContext.run("pos-race", () -> assertEquals(1, store.list("PosPriceBook", Map.of(), 10, 0).size()));
    }

    @Test
    void aBookMadeDuringAChangeIsTheOldMenuAndTheNextOneTheNew() throws Exception {
        cafe("pos-during");
        List<String> outcome = overlapping("pos-during", () -> {
            store.update("Item", "LATTE", Map.of("sale_price", 49000));
            return submitted(offer(Map.of()));
        }, this::make);
        TenantContext.run("pos-during", () -> {
            assertEquals(45000, price(outcome.get(1)).total());
            assertEquals(44100, price(make()).total());
            assertEquals(45000, price(outcome.get(1)).total());
        });
    }

    @Test
    void aPromotionCancelledTwiceAtOnceIsCancelledOnce() throws Exception {
        cafe("pos-twice");
        String name = TenantContext.call("pos-twice", () -> submitted(offer(Map.of())));
        List<String> outcome = overlapping("pos-twice", () -> store.cancel("PosPromotion", name).orElseThrow().name(), () -> store.cancel("PosPromotion", name).orElseThrow().name());
        assertEquals(List.of(name, "doc.concurrent-modification"), outcome);
        TenantContext.run("pos-twice", () -> assertEquals(List.of(), promotions(make())));
    }

    // --- Size and language ---

    @Test
    void imagesOfItemsAreNotLoadedForABook() {
        cafe("pos-images");
        TenantContext.run("pos-images", () -> {
            byte[] image = new byte[500_000];
            new java.util.Random(1).nextBytes(image);
            String text = java.util.Base64.getEncoder().encodeToString(image);
            for (int i = 0; i < 40; i++) {
                store.insert("Item", Map.of("code", "PIC-" + i, "title", "Pic", "group", "COFFEE", "stock_unit", "CUP", "sellable", true, "sale_price", 30000, "tax_category", "VAT8", "image", text), "fixture");
            }
            String version = make();
            var memory = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
            long before = memory.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            assertEquals(version, make());   // nothing changed, and all of it had to be compared
            long used = memory.getCurrentThreadAllocatedBytes() - before;
            System.out.printf("unchanged price book, 40 images of 500 KB: %d KB allocated, %d ms%n", used / 1024, (System.nanoTime() - start) / 1_000_000);
            assertTrue(used < 10_000_000, used + " bytes for images of 20,000,000");
        });
    }

    @Test
    @TestSecurity(user = "u-cashier", roles = "/tenants/pos-size/cashier")
    void aMenuOfThreeHundredItemsIsASmallDownload() {
        cafe("pos-size");
        TenantContext.run("pos-size", () -> {
            for (int i = 0; i < 298; i++) {
                store.insert("Item", Map.of("code", "ITEM-" + i, "title", "Trà sữa trân châu đường đen số " + i, "group", i % 2 == 0 ? "COFFEE" : "BAKERY", "stock_unit", "CUP",
                        "sellable", true, "sale_price", 30000 + 1000 * (i % 40), "tax_category", "VAT8"), "fixture");
            }
            modifiers();
            for (int i = 0; i < 10; i++) submitted(offer(Map.of("priority", i, "applies_to", List.of(Map.of("item", "ITEM-" + i), Map.of("group", "BAKERY")))));
        });
        long start = System.nanoTime();
        byte[] body = in("pos-size").body("{}").post("/api/doc/PosPriceBook").then().statusCode(201).body("data.content.items", hasSize(300)).extract().asByteArray();
        System.out.printf("price book of 300 items: %d bytes, made in %d ms%n", body.length, (System.nanoTime() - start) / 1_000_000);
        assertTrue(body.length < 60_000, body.length + " bytes");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/pos-vi/admin")
    void labelsAndErrorsAreInVietnamese() {
        cafe("pos-vi");
        in("pos-vi").header("Accept-Language", "vi").get("/api/doctype/PosPromotion").then().statusCode(200).body("label", equalTo("Khuyến mãi"));
        in("pos-vi").header("Accept-Language", "vi").get("/api/doctype/ModifierGroup").then().statusCode(200).body("label", equalTo("Nhóm tùy chọn"));
        in("pos-vi").header("Accept-Language", "vi").body(percentOff(",\"start_time\":\"14h\",\"end_time\":\"17:00\"")).post("/api/doc/PosPromotion").then().statusCode(422)
                .body("errors", hasItems("trường 'start_time' phải là giờ từ 00:00 đến 23:59 viết theo dạng HH:MM, không phải '14h'"));
        String version = current("pos-vi");
        in("pos-vi").header("Accept-Language", "vi").body("{}").post("/api/doc/PosPriceBook").then().statusCode(409)
                .body("error", equalTo("không có gì thay đổi: bảng giá hiện hành là " + version));
    }
}
