package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.server.SaleTestApp.SaleHook;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.stock.Consumption;
import io.astra.spi.stock.Consumption.Change;
import io.astra.spi.stock.Consumption.Gap;
import io.astra.spi.stock.Consumption.Line;
import io.astra.spi.stock.Consumption.Reason;
import io.astra.spi.stock.Consumption.Result;
import io.astra.spi.stock.StockLedger;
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
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a drink is made of: who may say so, which recipe counts, and what selling the drink takes from stock. */
@QuarkusTest
class RecipeTest {

    @Inject DocumentStore store;
    @Inject TenantTransactions tx;
    @Inject Consumption consumption;
    @Inject StockLedger stock;
    @Inject BusinessClock clock;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private static ValidatableResponse create(String tenant, String body) {
        return in(tenant).body(body).post("/api/doc/Recipe").then();
    }

    private static ValidatableResponse mcp(String tenant, String tool, String arguments) {
        return in(tenant).header("Accept", "application/json, text/event-stream")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}")
                .post("/mcp").then().statusCode(200);
    }

    private static String ingredient(String item, String qty, String unit) {
        return "{\"item\":\"" + item + "\",\"quantity\":" + qty + ",\"unit\":\"" + unit + "\"}";
    }

    private static String recipe(String item, String more, String... rows) {
        return "{\"item\":\"" + item + "\"" + more + ",\"ingredients\":[" + String.join(",", rows) + "]}";
    }

    /** Units, ingredients and drinks, written through the kernel without a caller's permissions. */
    private void cafe(String tenant) {
        TenantContext.run(tenant, () -> {
            for (String unit : List.of("L", "ML", "KG", "G")) store.insert("UoM", Map.of("code", unit, "title", unit, "allow_fractions", true), "fixture");
            for (String unit : List.of("CUP", "BOTTLE", "CARTON")) store.insert("UoM", Map.of("code", unit, "title", unit), "fixture");
            store.insert("ItemGroup", Map.of("code", "COFFEE", "title", "Coffee"), "fixture");
            store.insert("TaxCategory", Map.of("code", "VAT8", "receipt_label", "VAT 8%", "rate_percent", 8), "fixture");
            store.insert("Warehouse", Map.of("code", "W1", "title", "Warehouse 1"), "fixture");
            stocked("MILK", "L", List.of(Map.of("unit", "ML", "factor", 0.001), Map.of("unit", "CARTON", "factor", 12)));
            stocked("COFFEE", "KG", List.of(Map.of("unit", "G", "factor", 0.001)));
            stocked("SUGAR", "KG", List.of(Map.of("unit", "G", "factor", 0.001)));
            sold("LATTE", false);
            sold("SHOT", false);
            sold("WATER", true);
        });
    }

    private void stocked(String code, String unit, List<Map<String, Object>> units) {
        store.insert("Item", Map.of("code", code, "title", code, "group", "COFFEE", "stock_unit", unit, "stocked", true, "units", units), "fixture");
    }

    private void sold(String code, boolean stocked) {
        store.insert("Item", Map.of("code", code, "title", code, "group", "COFFEE", "stock_unit", stocked ? "BOTTLE" : "CUP", "stocked", stocked,
                "sellable", true, "sale_price", 45000, "tax_category", "VAT8"), "fixture");
    }

    private static Map<String, Object> row(String item, Object qty, String unit, Object waste) {
        return Map.of("item", item, "quantity", qty, "unit", unit, "waste_percent", waste);
    }

    @SafeVarargs
    private String draft(String item, String size, Map<String, Object>... rows) {
        return store.insert("Recipe", Map.of("item", item, "size", size, "ingredients", List.of(rows)), "fixture").name();
    }

    @SafeVarargs
    private String submitted(String item, String size, Map<String, Object>... rows) {
        return store.submit("Recipe", draft(item, size, rows)).orElseThrow().name();
    }

    private static Line line(String row, String item, String size, int qty, Change... changes) {
        return new Line(row, item, size, BigDecimal.valueOf(qty), List.of(changes));
    }

    private static Change change(String item, String qty, String unit) { return Change.by(item, new BigDecimal(qty), unit); }

    /** Item → quantity and unit of one sold line, which must be complete. */
    private Map<String, String> uses(Line line) {
        Result result = consumption.of(List.of(line));
        assertEquals(List.of(), result.gaps());
        Map<String, String> out = new TreeMap<>();
        result.uses().forEach(u -> out.put(u.item(), u.qty() + " " + u.unit()));
        return out;
    }

    private List<String> active(String item) {
        return store.list("Recipe", Map.of("item", item, "active", "true"), 10, 0).stream().map(Document::name).toList();
    }

    // --- What a recipe must hold ---

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/rcp-rules/store-manager")
    void aRecipeMakesASoldItemOutOfStockedOnes() {
        cafe("rcp-rules");
        String milk = ingredient("MILK", "200", "ML");
        create("rcp-rules", recipe("LATTE", ",\"size\":\"  L \"", milk)).statusCode(201)
                .body("data.size", equalTo("L")).body("data.yield", equalTo(1)).body("data.active", equalTo(false)).body("data.ingredients[0].waste_percent", equalTo(0));
        create("rcp-rules", recipe("MILK", "", milk)).statusCode(422)
                .body("details.code", contains("recipe.item-not-on-sale", "recipe.item-stocked")).body("details.field", contains("item", "item"));
        create("rcp-rules", recipe("WATER", "", milk)).statusCode(422).body("details.code", contains("recipe.item-stocked"));
        create("rcp-rules", recipe("NONE", "", milk)).statusCode(422).body("details.code", contains("doc.link.not-found"));
        create("rcp-rules", recipe("LATTE", ",\"active\":true", milk)).statusCode(422).body("details.code", contains("doctype.field.read-only"));
        create("rcp-rules", recipe("LATTE", "")).statusCode(422).body("details.code", contains("doctype.field.required")).body("details.field", contains("ingredients"));
        for (String yield : List.of("0", "-1")) {
            create("rcp-rules", recipe("LATTE", ",\"yield\":" + yield, milk)).statusCode(422)
                    .body("details.code", contains("recipe.quantity-invalid")).body("details.field", contains("yield"));
        }
        create("rcp-rules", recipe("LATTE", "", milk, ingredient("SHOT", "1", "CUP"))).statusCode(422)   // a recipe in a recipe
                .body("details.code", contains("recipe.ingredient-not-stocked")).body("details.field", contains("ingredients[1].item"));
        create("rcp-rules", recipe("LATTE", "", milk, ingredient("MILK", "1", "L"))).statusCode(422)
                .body("details.code", contains("recipe.ingredient-repeated")).body("details.field", contains("ingredients[1].item"));
        create("rcp-rules", recipe("LATTE", "", ingredient("MILK", "1", "G"))).statusCode(422)
                .body("details.code", contains("recipe.unit-not-listed")).body("details.field", contains("ingredients[0].unit"));
        for (String qty : List.of("0", "-5")) {
            create("rcp-rules", recipe("LATTE", "", ingredient("MILK", qty, "ML"))).statusCode(422)
                    .body("details.code", contains("recipe.quantity-invalid")).body("details.field", contains("ingredients[0].quantity"));
        }
        create("rcp-rules", recipe("LATTE", "", ingredient("MILK", "0.5", "ML"))).statusCode(201);
        create("rcp-rules", recipe("LATTE", "", ingredient("MILK", "0.5", "CARTON"))).statusCode(422)
                .body("details.code", contains("recipe.quantity-not-whole")).body("details.field", contains("ingredients[0].quantity"));
        create("rcp-rules", recipe("LATTE", "", ingredient("MILK", "1.0", "CARTON"))).statusCode(201);
        for (String waste : List.of("-1", "100")) {
            create("rcp-rules", recipe("LATTE", "", milk.replace("}", ",\"waste_percent\":" + waste + "}"))).statusCode(422)
                    .body("details.code", contains("recipe.waste-out-of-range")).body("details.field", contains("ingredients[0].waste_percent"));
        }
        create("rcp-rules", recipe("LATTE", "", milk.replace("}", ",\"waste_percent\":99.9}"))).statusCode(201);
        TenantContext.run("rcp-rules", () -> store.update("Item", "SUGAR", Map.of("active", false)));
        create("rcp-rules", recipe("LATTE", "", ingredient("SUGAR", "5", "G"))).statusCode(422).body("details.code", contains("recipe.ingredient-inactive"));
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/rcp-submit/store-manager")
    void aDraftIsCheckedAgainWhenSubmittedAndFixedAfterwards() {
        cafe("rcp-submit");
        String name = create("rcp-submit", recipe("LATTE", "", ingredient("MILK", "200", "ML"))).statusCode(201).extract().path("name");
        TenantContext.run("rcp-submit", () -> store.update("Item", "MILK", Map.of("units", List.of())));
        in("rcp-submit").post("/api/doc/Recipe/" + name + "/submit").then().statusCode(422).body("details.code", contains("recipe.unit-not-listed"));
        TenantContext.run("rcp-submit", () -> store.update("Item", "MILK", Map.of("units", List.of(Map.of("unit", "ML", "factor", 0.001)))));
        in("rcp-submit").post("/api/doc/Recipe/" + name + "/submit").then().statusCode(200).body("data.active", equalTo(true));
        in("rcp-submit").body("{\"yield\":2}").put("/api/doc/Recipe/" + name).then().statusCode(422).body("details.code", contains("doc.submitted-immutable"));
        in("rcp-submit").post("/api/doc/Recipe/" + name + "/cancel").then().statusCode(200).body("data.active", equalTo(false));
        in("rcp-submit").post("/api/doc/Recipe/" + name + "/amend").then().statusCode(201).body("data.active", equalTo(false)).body("docstatus", equalTo(0));
    }

    // --- Which recipe counts ---

    @Test
    void aNewRecipeReplacesTheActiveOneOfItsSizeAndCancellingRevivesNone() {
        cafe("rcp-replace");
        TenantContext.run("rcp-replace", () -> {
            String first = submitted("LATTE", "", row("MILK", 200, "ML", 0));
            String large = submitted("LATTE", "L", row("MILK", 300, "ML", 0));
            assertEquals(Map.of("MILK", "0.200000 L"), uses(line("a", "LATTE", null, 1)));
            String second = submitted("LATTE", " ", row("MILK", 250, "ML", 0));
            assertEquals(List.of(second, large), active("LATTE"));
            assertEquals(1, store.get("Recipe", first).orElseThrow().docstatus());
            assertEquals(Map.of("MILK", "0.250000 L"), uses(line("a", "LATTE", "S", 1)));
            assertEquals(Map.of("MILK", "0.300000 L"), uses(line("a", "LATTE", "L", 1)));

            store.cancel("Recipe", first);   // was not active any more: nothing changes
            assertEquals(List.of(second, large), active("LATTE"));
            store.cancel("Recipe", second);
            assertEquals(List.of(large), active("LATTE"));
            assertEquals(List.of(new Gap("a", "LATTE", Reason.NO_RECIPE)), consumption.of(List.of(line("a", "LATTE", null, 1))).gaps());
        });
    }

    @Test
    void oneSizeInTwoSpellingsHasOneActiveRecipe() {
        cafe("rcp-spelling");
        TenantContext.run("rcp-spelling", () -> {
            submitted("LATTE", "L", row("MILK", 300, "ML", 0));
            String lower = submitted("LATTE", " l ", row("MILK", 310, "ML", 0));
            assertEquals(List.of(lower), active("LATTE"));
            assertEquals("l", store.get("Recipe", lower).orElseThrow().getString("size"));   // shown as it was typed
            assertEquals(Map.of("MILK", "0.310000 L"), uses(line("a", "LATTE", "L", 1)));

            String apart = "Lo\u031b\u0301n";   // every accent a character of its own, as a Mac may send it
            submitted("LATTE", apart, row("MILK", 400, "ML", 0));
            assertEquals(Map.of("MILK", "0.400000 L"), uses(line("a", "LATTE", "L\u1edbn", 1)));
            String together = submitted("LATTE", "L\u1edbn", row("MILK", 410, "ML", 0));
            assertEquals(List.of(together, lower), active("LATTE"));
            assertEquals(Map.of("MILK", "0.410000 L"), uses(line("a", "LATTE", apart, 1)));
        });
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/rcp-overlay/admin")
    void anOverlayCannotMakeADraftCount() {
        cafe("rcp-overlay");
        in("rcp-overlay").contentType("text/plain").body("fields: { modify: [ { name: active, default: true } ] }").put("/api/overlay/Recipe").then().statusCode(200);
        TenantContext.run("rcp-overlay", () -> {
            draft("LATTE", "", row("MILK", 100, "ML", 0));
            assertEquals(List.of(new Gap("a", "LATTE", Reason.NO_RECIPE)), consumption.of(List.of(line("a", "LATTE", null, 1))).gaps());
            String first = submitted("LATTE", "", row("MILK", 200, "ML", 0));
            String second = submitted("LATTE", "", row("MILK", 300, "ML", 0));
            draft("LATTE", "", row("MILK", 400, "ML", 0));
            assertEquals("false", store.get("Recipe", first).orElseThrow().getString("active"));
            assertEquals("true", store.get("Recipe", second).orElseThrow().getString("active"));
            assertEquals(Map.of("MILK", "0.300000 L"), uses(line("a", "LATTE", null, 1)));
        });
    }

    /** Runs {@code second} while the transaction of {@code first} is still open, and gives what each returned or was refused with. */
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

    /** Returns once somebody waits for a lock, or after ten seconds when nobody has to. */
    private static void awaitWaiter(Connection conn) throws Exception {
        for (int i = 0; i < 200 && count(conn, "SELECT count(*) FROM pg_locks WHERE NOT granted") == 0; i++) Thread.sleep(50);
    }

    private static long count(Connection conn, String query) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(query); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void twoRecipesSubmittedAtOnceLeaveOneActive() throws Exception {
        cafe("rcp-race");
        List<String> drafts = new ArrayList<>();
        TenantContext.run("rcp-race", () -> {
            submitted("LATTE", "", row("MILK", 100, "ML", 0));
            drafts.add(draft("LATTE", "", row("MILK", 200, "ML", 0)));
            drafts.add(draft("LATTE", "", row("MILK", 300, "ML", 0)));
        });
        overlapping("rcp-race", () -> store.submit("Recipe", drafts.get(0)).orElseThrow().name(), () -> store.submit("Recipe", drafts.get(1)).orElseThrow().name());
        TenantContext.run("rcp-race", () -> assertEquals(List.of(drafts.get(1)), active("LATTE")));
    }

    @Test
    void aFirstRecipeSubmittedTwiceAtOnceLeavesOneActive() throws Exception {
        cafe("rcp-first");   // without an older recipe there is no row that both would change
        List<String> drafts = new ArrayList<>();
        TenantContext.run("rcp-first", () -> {
            drafts.add(draft("LATTE", "", row("MILK", 200, "ML", 0)));
            drafts.add(draft("LATTE", "", row("MILK", 300, "ML", 0)));
        });
        overlapping("rcp-first", () -> store.submit("Recipe", drafts.get(0)).orElseThrow().name(), () -> store.submit("Recipe", drafts.get(1)).orElseThrow().name());
        TenantContext.run("rcp-first", () -> assertEquals(List.of(drafts.get(1)), active("LATTE")));
    }

    @Test
    void aSaleDuringAReplacementFindsARecipeAndACancelDoesNotUndoIt() throws Exception {
        cafe("rcp-gap");
        List<String> names = new ArrayList<>();
        TenantContext.run("rcp-gap", () -> {
            names.add(submitted("LATTE", "", row("MILK", 200, "ML", 0)));
            names.add(draft("LATTE", "", row("MILK", 300, "ML", 0)));
        });
        AtomicReference<Map<String, String>> meanwhile = new AtomicReference<>();
        List<String> outcomes = overlapping("rcp-gap", () -> store.submit("Recipe", names.get(1)).orElseThrow().name(), () -> {
            meanwhile.set(uses(line("a", "LATTE", null, 1)));
            return store.cancel("Recipe", names.get(0)).orElseThrow().name();
        });
        assertEquals(Map.of("MILK", "0.200000 L"), meanwhile.get());
        assertEquals("doc.concurrent-modification", outcomes.get(1));
        TenantContext.run("rcp-gap", () -> {
            assertEquals(List.of(names.get(1)), active("LATTE"));
            assertEquals(Map.of("MILK", "0.300000 L"), uses(line("a", "LATTE", null, 1)));
        });
    }

    @Test
    void aRecipeSubmittedDuringACancelTakesItsPlace() throws Exception {
        cafe("rcp-cancel");
        List<String> names = new ArrayList<>();
        TenantContext.run("rcp-cancel", () -> {
            names.add(submitted("LATTE", "", row("MILK", 200, "ML", 0)));
            names.add(draft("LATTE", "", row("MILK", 300, "ML", 0)));
        });
        assertEquals(names, overlapping("rcp-cancel", () -> store.cancel("Recipe", names.get(0)).orElseThrow().name(), () -> store.submit("Recipe", names.get(1)).orElseThrow().name()));
        TenantContext.run("rcp-cancel", () -> assertEquals(List.of(names.get(1)), active("LATTE")));
    }

    // --- What a sale takes from stock ---

    @Test
    @TestSecurity(user = "u-cashier", roles = "/tenants/rcp-sale/cashier")
    void aCashierSellsWhatTheyMayNotLookUp() {
        cafe("rcp-sale");
        TenantContext.run("rcp-sale", () -> {
            submitted("LATTE", "", row("MILK", 200, "ML", 5), row("COFFEE", 18, "G", 0), row("SUGAR", 10, "G", 10));
            submitted("SHOT", "", row("COFFEE", 18, "G", 10));
        });
        AtomicReference<Result> result = new AtomicReference<>();
        SaleHook.ON_SUBMIT.put("RCP-1", () -> {   // inside the request, as this cashier
            result.set(consumption.of(List.of(line("r1", "LATTE", null, 2, change("SHOT", "1", "CUP"), Change.toShare("SUGAR", BigDecimal.ZERO)), line("r2", "WATER", null, 1))));
            stock.post("TestSale", "RCP-1", clock.today(), result.get().uses().stream().map(u -> u.issuedFrom("W1")).toList());
        });
        try {
            in("rcp-sale").body("{\"receipt\":\"RCP-1\"}").post("/api/doc/TestSale?submit=true").then().statusCode(201).body("docstatus", equalTo(1));
        } finally {
            SaleHook.ON_SUBMIT.remove("RCP-1");
        }
        assertEquals(List.of(), result.get().gaps());
        TenantContext.run("rcp-sale", () -> {
            // Two lattes: 2 × 200 ml × 1.05 of milk, 2 × (18 g + 18 g × 1.1) of coffee, no sugar
            assertEquals(0, new BigDecimal("-0.42").compareTo(stock.balance("MILK", "W1").qty()));
            assertEquals(0, new BigDecimal("-0.0756").compareTo(stock.balance("COFFEE", "W1").qty()));
            assertEquals(0, new BigDecimal("-1").compareTo(stock.balance("WATER", "W1").qty()));
            assertEquals(3, stock.balances("W1").size());
        });
    }

    @Test
    void aBatchIsSharedByWhatItMakes() {
        cafe("rcp-yield");
        TenantContext.run("rcp-yield", () -> {
            String name = store.insert("Recipe", Map.of("item", "LATTE", "yield", 3, "ingredients", List.of(row("MILK", 1, "L", 0))), "fixture").name();
            store.submit("Recipe", name);
            assertEquals(Map.of("MILK", "0.333333 L"), uses(line("a", "LATTE", null, 1)));
            assertEquals(Map.of("MILK", "1.000000 L"), uses(line("a", "LATTE", null, 3)));
        });
    }

    @Test
    void anItemChangedAfterwardsNeverStopsASale() {
        cafe("rcp-later");
        TenantContext.run("rcp-later", () -> {
            submitted("LATTE", "", row("MILK", 200, "ML", 0), row("COFFEE", 18, "G", 0), row("SUGAR", 10, "G", 0));
            store.update("Item", "COFFEE", Map.of("units", List.of(Map.of("unit", "G", "factor", 0.002))));   // corrected: recipes follow
            store.update("Item", "MILK", Map.of("units", List.of()));
            store.update("Item", "SUGAR", Map.of("stocked", false));
            Result result = consumption.of(List.of(line("a", "LATTE", null, 1)));
            assertEquals(List.of(new Gap("a", "MILK", Reason.UNKNOWN_UNIT), new Gap("a", "SUGAR", Reason.NOT_STOCKED)), result.gaps());
            assertEquals(List.of(new Consumption.Use("a/1", "a", "COFFEE", new BigDecimal("0.036000"), "KG")), result.uses());
            stock.post("TestSale", "LATER", clock.today(), result.uses().stream().map(u -> u.issuedFrom("W1")).toList());   // the ledger agrees

            store.update("Item", "LATTE", Map.of("stocked", true));   // from now on it is bought ready made
            assertEquals(Map.of("LATTE", "1.000000 CUP"), uses(line("a", "LATTE", null, 1)));
        });
    }

    @Test
    void aReceiptOfFiftyLinesReadsEachItemAndRecipeOnce() {
        cafe("rcp-many");
        TenantContext.run("rcp-many", () -> {
            for (String size : List.of("", "M", "L")) submitted("LATTE", size, row("MILK", 200, "ML", 0), row("COFFEE", 18, "G", 0));
            submitted("SHOT", "", row("COFFEE", 9, "G", 0));
            List<Line> lines = new ArrayList<>();
            for (int i = 0; i < 50; i++) lines.add(line("r" + i, "LATTE", List.of("S", "M", "L").get(i % 3), 1, change("SHOT", "1", "CUP"), change("SUGAR", "5", "G")));
            long scans = scans(lines, 150);
            // Five items and the recipes of two of them. A plan may combine two indexes for the recipes.
            assertTrue(scans >= 7 && scans <= 9, "scans: " + scans);
        });
    }

    @Test
    void differentDrinksAddTheirOwnReadsAndNoMore() {
        cafe("rcp-menu");
        TenantContext.run("rcp-menu", () -> {
            for (int i = 0; i < 10; i++) stocked("I" + i, "KG", List.of(Map.of("unit", "G", "factor", 0.001)));
            List<Line> lines = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                sold("D" + i, false);
                submitted("D" + i, "", row("I" + i % 10, 1, "G", 0), row("I" + (i + 1) % 10, 1, "G", 0), row("I" + (i + 2) % 10, 1, "G", 0));
                lines.add(line("r" + i, "D" + i, null, 1));
            }
            // 20 drinks, 20 times recipes and 10 ingredients; a plan may combine two indexes for each lookup of recipes
            long scans = scans(lines, 60);
            assertTrue(scans >= 50 && scans <= 70, "scans: " + scans);
        });
    }

    /** PostgreSQL's own count of the table and index scans that working out {@code lines} starts: one for each query. */
    private long scans(List<Line> lines, int uses) {
        String scanned = "SELECT seq_scan + coalesce(idx_scan, 0) FROM pg_stat_xact_user_tables WHERE relname = 'astra_doc'";
        return tx.inTenantTx(conn -> {
            long before = count(conn, scanned);
            assertEquals(uses, consumption.of(lines).uses().size());
            return count(conn, scanned) - before;
        });
    }

    // --- Who may see and change recipes ---

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/rcp-manager/store-manager")
    void aStoreManagerWritesRecipes() {
        cafe("rcp-manager");
        String name = in("rcp-manager").body(recipe("LATTE", "", ingredient("MILK", "200", "ML"))).post("/api/doc/Recipe?submit=true").then().statusCode(201)
                .body("data.active", equalTo(true)).extract().path("name");
        in("rcp-manager").get("/api/doc/Recipe").then().statusCode(200).body("name", contains(name));
        in("rcp-manager").post("/api/doc/Recipe/" + name + "/cancel").then().statusCode(200);
    }

    /** The name of a submitted recipe and of a draft. */
    private List<String> secret(String tenant) {
        cafe(tenant);
        return TenantContext.call(tenant, () -> List.of(submitted("LATTE", "", row("MILK", 200, "ML", 0)), draft("LATTE", "L", row("MILK", 300, "ML", 0))));
    }

    private static void changesNothing(String tenant, List<String> names) {
        String body = recipe("LATTE", "", ingredient("MILK", "1", "ML"));
        create(tenant, body).statusCode(403);
        in(tenant).body(body).post("/api/doc/Recipe?submit=true").then().statusCode(403);
        in(tenant).body("{\"yield\":2}").put("/api/doc/Recipe/" + names.get(1)).then().statusCode(403);
        in(tenant).post("/api/doc/Recipe/" + names.get(1) + "/submit").then().statusCode(403);
        in(tenant).post("/api/doc/Recipe/" + names.get(0) + "/cancel").then().statusCode(403);
        mcp(tenant, "create_document", "{\"doctype\":\"Recipe\",\"data\":" + body + "}").body("result.isError", equalTo(true));
    }

    private static void seesNothing(String tenant, List<String> names) {
        in(tenant).get("/api/doc/Recipe").then().statusCode(403);
        in(tenant).get("/api/doc/Recipe/" + names.get(0)).then().statusCode(403);
        mcp(tenant, "list_doctypes", "{}").body("result.isError", equalTo(false)).body("result.structuredContent.items.name", hasItem("Item"))
                .body("result.structuredContent.items.name", not(hasItem("Recipe"))).body("result.structuredContent.items.name", not(hasItem("RecipeIngredient")));
        mcp(tenant, "search_documents", "{\"doctype\":\"Recipe\"}").body("result.isError", equalTo(true));
        mcp(tenant, "get_document", "{\"doctype\":\"Recipe\",\"name\":\"" + names.get(0) + "\"}").body("result.isError", equalTo(true));
    }

    @Test
    @TestSecurity(user = "u-accountant", roles = "/tenants/rcp-accountant/accountant")
    void anAccountantReadsRecipesOnly() {
        List<String> names = secret("rcp-accountant");
        in("rcp-accountant").get("/api/doc/Recipe").then().statusCode(200).body("$", hasSize(2));
        mcp("rcp-accountant", "search_documents", "{\"doctype\":\"Recipe\"}").body("result.isError", equalTo(false)).body("result.structuredContent.items", hasSize(2));
        changesNothing("rcp-accountant", names);
    }

    @Test
    @TestSecurity(user = "u-cashier", roles = "/tenants/rcp-cashier/cashier")
    void aCashierDoesNotSeeRecipes() {
        List<String> names = secret("rcp-cashier");
        seesNothing("rcp-cashier", names);
        changesNothing("rcp-cashier", names);
    }

    @Test
    @TestSecurity(user = "u-bot", roles = "/tenants/rcp-bot/release-bot")
    void anAgentReadsRecipesOnly() {   // to say which sales took an ingredient that is missing
        List<String> names = secret("rcp-bot");
        in("rcp-bot").get("/api/doc/Recipe").then().statusCode(200).body("$", hasSize(2));
        changesNothing("rcp-bot", names);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = {"/tenants/rcp-iso-a/admin", "/tenants/rcp-iso-b/admin"})
    void aRecipeStaysInsideItsTenant() {
        List<String> names = secret("rcp-iso-a");
        cafe("rcp-iso-b");   // the same item codes
        in("rcp-iso-b").get("/api/doc/Recipe").then().statusCode(200).body("$", hasSize(0));
        in("rcp-iso-b").get("/api/doc/Recipe/" + names.get(0)).then().statusCode(404);
        TenantContext.run("rcp-iso-b", () -> {
            assertEquals(List.of(new Gap("a", "LATTE", Reason.NO_RECIPE)), consumption.of(List.of(line("a", "LATTE", null, 1))).gaps());
            submitted("LATTE", "", row("MILK", 50, "ML", 0));
            assertEquals(Map.of("MILK", "0.050000 L"), uses(line("a", "LATTE", null, 1)));
        });
        TenantContext.run("rcp-iso-a", () -> assertEquals(Map.of("MILK", "0.200000 L"), uses(line("a", "LATTE", null, 1))));   // still active here
    }

    // --- Languages ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/rcp-vi/admin")
    void labelsAndErrorsAreInVietnamese() {
        cafe("rcp-vi");
        in("rcp-vi").header("Accept-Language", "vi").get("/api/doctype/Recipe").then().statusCode(200).body("label", equalTo("Công thức"));
        in("rcp-vi").header("Accept-Language", "vi").body(recipe("LATTE", "", ingredient("MILK", "0.5", "CARTON"))).post("/api/doc/Recipe").then().statusCode(422)
                .body("errors", contains("trường 'ingredients[0].quantity' phải là số nguyên, không phải 0.5: đơn vị CARTON không cho phép số lẻ"));
    }
}
