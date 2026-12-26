package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The master data that shops share: what each document must hold, and which role may see it. */
@QuarkusTest
class ErpCoreTest {

    private static final String COMPANY = "{\"legal_name\":\"Công ty TNHH Cà Phê Mai\",\"tax_code\":\"0312345678\",\"address\":\"1 Lê Lợi, Quận 1\",\"tax_method\":\"Deduction\"}";

    @Inject DocumentStore store;
    @Inject TenantTransactions tx;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private static ValidatableResponse create(String tenant, String doctype, String body) {
        return in(tenant).body(body).post("/api/doc/" + doctype).then();
    }

    private static ValidatableResponse change(String tenant, String doctype, String name, String body) {
        return in(tenant).body(body).put("/api/doc/" + doctype + "/" + name).then();
    }

    private static ValidatableResponse mcp(String tenant, String tool, String arguments) {
        return in(tenant).header("Accept", "application/json, text/event-stream")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}")
                .post("/mcp").then().statusCode(200);
    }

    /** A small café, written through the kernel without a caller's permissions. */
    private void cafe(String tenant) {
        TenantContext.run(tenant, () -> {
            for (List<Object> u : List.<List<Object>>of(List.of("L", "Litre", true), List.of("CARTON", "Carton", false), List.of("BOTTLE", "Bottle", false), List.of("CUP", "Cup", false))) {
                store.insert("UoM", Map.of("code", u.get(0), "title", u.get(1), "allow_fractions", u.get(2)), "fixture");
            }
            store.insert("ItemGroup", Map.of("code", "COFFEE", "title", "Coffee"), "fixture");
            store.insert("TaxCategory", Map.of("code", "VAT8", "receipt_label", "VAT 8%", "rate_percent", 8), "fixture");
            store.insert("Store", Map.of("code", "S1", "title", "Store 1", "address", "1 Lê Lợi"), "fixture");
            store.insert("Store", Map.of("code", "S2", "title", "Store 2", "address", "2 Lê Lợi"), "fixture");
            store.insert("Warehouse", Map.of("code", "W1", "title", "Warehouse 1", "store", "S1"), "fixture");
            store.insert("Warehouse", Map.of("code", "SHARED", "title", "Central kitchen"), "fixture");
            store.insert("Item", Map.of("code", "LATTE", "title", "Latte", "group", "COFFEE", "stock_unit", "CUP", "sellable", true,
                    "sale_price", 45000, "tax_category", "VAT8"), "fixture");
        });
    }

    private static String milk(String more) {
        return "{\"code\":\"MILK\",\"title\":\"Milk\",\"group\":\"COFFEE\",\"stock_unit\":\"L\",\"stocked\":true" + more + "}";
    }

    // --- Company ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-company/admin")
    void aTenantHasOneCompany() {
        create("erp-company", "Company", COMPANY).statusCode(201).body("name", equalTo("company")).body("data.tax_method", equalTo("Deduction"));
        create("erp-company", "Company", COMPANY).statusCode(422).body("details[0].code", equalTo("doc.already-exists"));
        create("erp-company", "Company", COMPANY.replace("{", "{\"company_id\":\"second\",")).statusCode(422).body("details[0].code", equalTo("doctype.field.read-only"));
        // An overlay may change a field's default, and still not make room for a second company
        in("erp-company").contentType("text/plain").body("fields: { modify: [ { name: company_id, default: second } ] }").put("/api/overlay/Company").then().statusCode(200);
        create("erp-company", "Company", COMPANY).statusCode(422).body("details[0].code", equalTo("doc.already-exists"));
        change("erp-company", "Company", "company", "{\"tax_method\":\"Direct\"}").statusCode(200).body("data.tax_method", equalTo("Direct"));
        change("erp-company", "Company", "company", "{\"tax_method\":\"None\"}").statusCode(422).body("details[0].code", equalTo("doctype.field.not-an-option"));
        in("erp-company").get("/api/doc/Company").then().body("$", hasSize(1));
    }

    @Test
    void twoCompaniesCreatedAtOnceLeaveOne() throws Exception {
        Map<String, Object> company = Map.of("legal_name", "Mai", "tax_code", "0312345678", "address", "1 Lê Lợi", "tax_method", "Direct");
        CyclicBarrier together = new CyclicBarrier(2);
        List<String> outcomes = race("erp-race", () -> tx.inTenantTx(conn -> {
            together.await();
            String name = store.insert("Company", company, "u").name();
            Thread.sleep(300);   // still uncommitted while the other one inserts: only the unique key can tell
            return name;
        }));
        assertEquals(List.of("company", "doc.already-exists"), outcomes.stream().sorted().toList());
        TenantContext.run("erp-race", () -> assertEquals(1, store.list("Company", Map.of(), 10, 0).size()));
    }

    /** Runs the work twice at the same time and gives what each returned, or the code it was refused with. */
    private static List<String> race(String tenant, Callable<String> work) throws Exception {
        return race(tenant, work, work);
    }

    private static List<String> race(String tenant, Callable<String> one, Callable<String> other) throws Exception {
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> running = new ArrayList<>();
            for (Callable<String> work : List.of(one, other)) {
                running.add(threads.submit(() -> TenantContext.call(tenant, () -> {
                    try {
                        return work.call();
                    } catch (DocValidationException refused) {
                        return refused.messages().getFirst().code();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                })));
            }
            List<String> outcomes = new ArrayList<>();
            for (Future<String> f : running) outcomes.add(f.get());
            return outcomes;
        }
    }

    // --- Stores and warehouses ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-store/admin")
    void aStoresDefaultWarehouseIsNotAnotherStores() {
        cafe("erp-store");
        change("erp-store", "Store", "S1", "{\"default_warehouse\":\"W1\"}").statusCode(200).body("data.active", equalTo(true));
        change("erp-store", "Store", "S2", "{\"default_warehouse\":\"W1\"}").statusCode(422)
                .body("details.code", contains("erp.store.warehouse-of-another")).body("details[0].field", equalTo("default_warehouse"))
                .body("errors[0]", equalTo("field 'default_warehouse': warehouse W1 belongs to store S1"));
        create("erp-store", "Store", "{\"code\":\"S3\",\"title\":\"Store 3\",\"address\":\"x\",\"default_warehouse\":\"W1\"}").statusCode(422)
                .body("details.code", contains("erp.store.warehouse-of-another"));
        change("erp-store", "Store", "S2", "{\"default_warehouse\":\"NOWHERE\"}").statusCode(422).body("details.code", contains("doc.link.not-found"));

        // A warehouse without a store serves several, until one of them would have to give it up
        change("erp-store", "Store", "S1", "{\"default_warehouse\":\"SHARED\"}").statusCode(200);
        change("erp-store", "Store", "S2", "{\"default_warehouse\":\"SHARED\"}").statusCode(200);
        change("erp-store", "Warehouse", "SHARED", "{\"store\":\"S1\"}").statusCode(422)
                .body("details.code", contains("erp.warehouse.default-elsewhere")).body("details[0].field", equalTo("store"));
        change("erp-store", "Store", "S2", "{\"default_warehouse\":null}").statusCode(200);
        change("erp-store", "Warehouse", "SHARED", "{\"store\":\"S1\"}").statusCode(200);
        change("erp-store", "Warehouse", "SHARED", "{\"store\":\"S2\"}").statusCode(422).body("details.code", contains("erp.warehouse.default-elsewhere"));
        change("erp-store", "Store", "S1", "{\"title\":\"Renamed\"}").statusCode(200);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-closed/admin")
    void aWorkingStoreSellsFromAWorkingWarehouse() {
        cafe("erp-closed");
        change("erp-closed", "Warehouse", "W1", "{\"active\":false}").statusCode(200);
        change("erp-closed", "Store", "S1", "{\"default_warehouse\":\"W1\"}").statusCode(422).body("details.code", contains("erp.store.warehouse-inactive"));
        change("erp-closed", "Store", "S1", "{\"default_warehouse\":\"W1\",\"active\":false}").statusCode(200);
        change("erp-closed", "Store", "S1", "{\"active\":true}").statusCode(422).body("details.code", contains("erp.store.warehouse-inactive"));
        change("erp-closed", "Warehouse", "W1", "{\"active\":true}").statusCode(200);
        change("erp-closed", "Store", "S1", "{\"active\":true}").statusCode(200);
        change("erp-closed", "Warehouse", "W1", "{\"active\":false}").statusCode(422).body("details.code", contains("erp.warehouse.in-use")).body("details[0].field", equalTo("active"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-overlay/admin")
    void anOverlayCannotLoosenWhatPostingsRelyOn() {
        cafe("erp-overlay");
        in("erp-overlay").contentType("text/plain").body("fields: { modify: [ { name: tax_method, required: false, options: [Deduction, Direct, Other] } ] }").put("/api/overlay/Company").then().statusCode(200);
        create("erp-overlay", "Company", COMPANY.replace("Deduction", "Other")).statusCode(422).body("details.code", contains("erp.company.tax-method"));
        create("erp-overlay", "Company", COMPANY.replace(",\"tax_method\":\"Deduction\"", "")).statusCode(422).body("details.code", contains("erp.company.tax-method"));
        in("erp-overlay").contentType("text/plain").body("fields: { modify: [ { name: stock_unit, required: false } ] }").put("/api/overlay/Item").then().statusCode(200);
        change("erp-overlay", "Item", "LATTE", "{\"stock_unit\":null}").statusCode(422).body("details.code", contains("erp.item.stock-unit-missing"));
    }

    @Test
    void aWarehouseCannotChangeHandsWhileAStoreTakesIt() throws Exception {
        cafe("erp-hands");
        CountDownLatch taken = new CountDownLatch(1);
        List<String> outcomes = race("erp-hands",
                () -> tx.inTenantTx(conn -> {
                    store.update("Store", "S1", Map.of("default_warehouse", "SHARED"));
                    taken.countDown();
                    Thread.sleep(700);   // not committed yet: the other save cannot see it
                    return "taken";
                }),
                () -> {
                    taken.await();
                    return store.update("Warehouse", "SHARED", Map.of("store", "S2")).orElseThrow().name();
                });
        assertEquals(List.of("taken", "doc.concurrent-modification"), outcomes);
    }

    // --- Codes ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-code/admin")
    void aMasterKeepsTheCodeOthersReferTo() {
        cafe("erp-code");
        Map<String, String> masters = Map.of("UoM", "L", "ItemGroup", "COFFEE", "TaxCategory", "VAT8", "Store", "S1", "Warehouse", "W1", "Item", "LATTE");
        masters.forEach((doctype, code) -> {
            in("erp-code").get("/api/doc/" + doctype + "/" + code).then().statusCode(200).body("data.code", equalTo(code));
            change("erp-code", doctype, code, "{\"code\":\"OTHER\"}").statusCode(422)
                    .body("details.code", contains("erp.code.fixed")).body("details[0].field", equalTo("code"));
        });
        create("erp-code", "UoM", "{\"code\":\"L\",\"title\":\"Litre\"}").statusCode(422).body("details[0].code", equalTo("doc.already-exists"));
    }

    // --- Tax ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-tax/admin")
    void aRateIsAPercentage() {
        for (String rate : List.of("-0.1", "100.01", "\"8\"")) {
            create("erp-tax", "TaxCategory", "{\"code\":\"T\",\"receipt_label\":\"T\",\"rate_percent\":" + rate + "}").statusCode(422)
                    .body("details.code", contains("erp.tax.rate-out-of-range")).body("details[0].field", equalTo("rate_percent"));
        }
        for (String rate : List.of("\"eight\"", "true")) {   // the kernel refuses these before the app looks at them
            create("erp-tax", "TaxCategory", "{\"code\":\"T\",\"receipt_label\":\"T\",\"rate_percent\":" + rate + "}").statusCode(422)
                    .body("details.code", contains("doctype.field.not-a-number")).body("details[0].field", equalTo("rate_percent"));
        }
        create("erp-tax", "TaxCategory", "{\"code\":\"T\",\"receipt_label\":\"T\"}").statusCode(422).body("details[0].code", equalTo("erp.tax.rate-out-of-range"));
        create("erp-tax", "TaxCategory", "{\"code\":\"FREE\",\"receipt_label\":\"T\",\"treatment\":\"Exempt\"}").statusCode(201);
        for (String rate : List.of("0", "8")) {
            change("erp-tax", "TaxCategory", "FREE", "{\"rate_percent\":" + rate + "}").statusCode(422).body("details.code", contains("erp.tax.exempt-has-rate"));
        }
        for (String rate : List.of("0", "100", "8.5")) {
            create("erp-tax", "TaxCategory", "{\"code\":\"T" + rate + "\",\"receipt_label\":\"T\",\"rate_percent\":" + rate + "}").statusCode(201);
        }
    }

    @Test
    @TestSecurity(user = "u-accountant", roles = "/tenants/erp-later/accountant")
    void anAccountantEntersARateBeforeItsDay() {
        cafe("erp-later");
        change("erp-later", "TaxCategory", "VAT8", "{\"later_rates\":[{\"first_day\":\"2031-07-01\",\"rate_percent\":12.5},{\"first_day\":\"2020-01-01\",\"rate_percent\":0}]}").statusCode(200)
                .body("data.rate_percent", equalTo(8)).body("data.later_rates.first_day", contains("2020-01-01", "2031-07-01")).body("data.later_rates.rate_percent", contains(0, 12.5f));
        String day = "{\"later_rates\":[{\"first_day\":\"2031-07-01\",\"rate_percent\":10},{\"first_day\":\"%s\",\"rate_percent\":%s}]}";
        change("erp-later", "TaxCategory", "VAT8", day.formatted("2031-07-01", "5")).statusCode(422)
                .body("details.code", contains("erp.tax.day-repeated")).body("details[0].field", equalTo("later_rates[1].first_day"));
        for (String rate : List.of("-0.1", "100.01")) {
            change("erp-later", "TaxCategory", "VAT8", day.formatted("2032-01-01", rate)).statusCode(422)
                    .body("details.code", contains("erp.tax.rate-out-of-range")).body("details[0].field", equalTo("later_rates[1].rate_percent"));
        }
        for (String wrong : List.of("soon", "2027-1-1", "2027-02-29", "01/01/2027", "2027-01-01T00:00:00")) {
            change("erp-later", "TaxCategory", "VAT8", day.formatted(wrong, "5")).statusCode(422)
                    .body("details.code", contains("erp.tax.day-invalid")).body("details[0].field", equalTo("later_rates[1].first_day"));
        }
        change("erp-later", "TaxCategory", "VAT8", "{\"later_rates\":[{\"rate_percent\":5}]}").statusCode(422);
        change("erp-later", "TaxCategory", "VAT8", "{\"later_rates\":[{\"first_day\":\"2031-07-01\"}]}").statusCode(422);
        TenantContext.run("erp-later", () -> store.insert("TaxCategory", Map.of("code", "FREE", "receipt_label", "x", "treatment", "Exempt"), "fixture"));
        change("erp-later", "TaxCategory", "FREE", "{\"later_rates\":[{\"first_day\":\"2031-07-01\",\"rate_percent\":0}]}").statusCode(422)
                .body("details.code", contains("erp.tax.exempt-has-rate")).body("details[0].field", equalTo("later_rates"));
    }

    // --- Items ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-item/admin")
    void anItemOnSaleHasAPriceAndATaxCategory() {
        cafe("erp-item");
        create("erp-item", "Item", milk("")).statusCode(201).body("data.sellable", equalTo(false)).body("data.active", equalTo(true));
        change("erp-item", "Item", "MILK", "{\"sellable\":true}").statusCode(422)
                .body("details.code", contains("erp.item.sellable-incomplete", "erp.item.sellable-incomplete"))
                .body("details.field", contains("sale_price", "tax_category"));
        for (String yes : List.of("\"true\"", "\"yes\"", "1")) {   // what only looks true cannot skip the price
            change("erp-item", "Item", "MILK", "{\"sellable\":" + yes + "}").statusCode(422)
                    .body("details.code", contains("doctype.field.not-a-boolean")).body("details.field", contains("sellable"));
        }
        change("erp-item", "Item", "MILK", "{\"sellable\":true,\"sale_price\":30000}").statusCode(422).body("details.field", contains("tax_category"));
        change("erp-item", "Item", "MILK", "{\"sellable\":true,\"sale_price\":0,\"tax_category\":\"VAT8\"}").statusCode(200);
        change("erp-item", "Item", "MILK", "{\"sale_price\":null}").statusCode(422).body("details.field", contains("sale_price"));
        change("erp-item", "Item", "MILK", "{\"sale_price\":-1}").statusCode(422).body("details.code", contains("erp.item.price-negative"));
        for (String price : List.of("\"1e60000000\"", "\"1e-60000000\"", "1e300", "100000000000000", "\"-1e60000000\"")) {   // refused before anything expands them
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> change("erp-item", "Item", "MILK", "{\"sale_price\":" + price + "}").statusCode(422)
                    .body("details.code", contains("doctype.field.amount-out-of-range")));
        }
        change("erp-item", "Item", "MILK", "{\"sale_price\":99999999999999}").statusCode(200);
        change("erp-item", "Item", "MILK", "{\"sale_price\":0.5}").statusCode(422).body("details.code", contains("doctype.field.too-precise"));
        change("erp-item", "Item", "MILK", "{\"group\":\"NONE\",\"stock_unit\":\"NONE\",\"tax_category\":\"NONE\"}").statusCode(422)
                .body("details.code", everyLinkMissing(3)).body("details.field", containsInAnyOrder("group", "stock_unit", "tax_category"));
        change("erp-item", "Item", "MILK", "{\"image\":\"iVBORw0KGgo=\"}").statusCode(200);
        change("erp-item", "Item", "MILK", "{\"image\":\"not an image\"}").statusCode(422).body("details[0].code", equalTo("doctype.field.not-base64"));
        in("erp-item").queryParam("sellable", "true").queryParam("group", "COFFEE").queryParam("stocked", "true").get("/api/doc/Item").then()
                .body("name", contains("MILK"));
        in("erp-item").get("/api/doctype/Item").then().body("fields.name", not(hasItem("cost")));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-filter/admin")
    void aFilterRefusesANumberTooLongToExpand() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> in("erp-filter").queryParam("cod_amount__gt", "1e60000000").get("/api/doc/CustomerOrder").then()
                .statusCode(422).body("details[0].code", equalTo("doctype.filter.wrong-type")));
    }

    private static org.hamcrest.Matcher<Iterable<? extends String>> everyLinkMissing(int times) {
        return contains(java.util.Collections.nCopies(times, "doc.link.not-found").toArray(String[]::new));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-units/admin")
    void otherUnitsConvertToTheStockUnit() {
        cafe("erp-units");
        create("erp-units", "Item", milk(",\"units\":[{\"unit\":\"CARTON\",\"factor\":12},{\"unit\":\"BOTTLE\",\"factor\":0.001}]")).statusCode(201)
                .body("data.units.unit", contains("CARTON", "BOTTLE")).body("data.units[0].factor", equalTo(12))
                .body("data.units[0].row_id", notNullValue());
        change("erp-units", "Item", "MILK", "{\"units\":[{\"unit\":\"CARTON\",\"factor\":12},{\"unit\":\"CARTON\",\"factor\":24},{\"unit\":\"L\",\"factor\":1}]}").statusCode(422)
                .body("details.code", contains("erp.item.unit-repeated", "erp.item.unit-is-stock-unit"))
                .body("details.field", contains("units[1].unit", "units[2].unit"));
        for (String factor : List.of("0", "-12", "\"12\"", "1000001", "0.0000001")) {
            change("erp-units", "Item", "MILK", "{\"units\":[{\"unit\":\"BOTTLE\",\"factor\":1},{\"unit\":\"CARTON\",\"factor\":" + factor + "}]}").statusCode(422)
                    .body("details.code", contains("erp.item.factor-invalid")).body("details.field", contains("units[1].factor"));
        }
        change("erp-units", "Item", "MILK", "{\"units\":[{\"unit\":\"BOTTLE\",\"factor\":1},{\"unit\":\"CARTON\",\"factor\":1e300}]}").statusCode(422)
                .body("details.code", contains("doctype.field.number-out-of-range")).body("details.field", contains("units[1].factor"));
        change("erp-units", "Item", "MILK", "{\"units\":[{\"unit\":\"CARTON\"}]}").statusCode(422)
                .body("details.code", contains("doctype.field.required")).body("details.field", contains("units[0].factor"));
        change("erp-units", "Item", "MILK", "{\"units\":[{\"unit\":\"NONE\",\"factor\":1}]}").statusCode(422)
                .body("details.code", contains("doc.link.not-found")).body("details.field", contains("units[0].unit"));
        // The stock unit cannot become one of the other units either
        change("erp-units", "Item", "MILK", "{\"stock_unit\":\"CARTON\"}").statusCode(422).body("details.code", contains("erp.item.unit-is-stock-unit"));
        change("erp-units", "Item", "MILK", "{\"units\":[]}").statusCode(200);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = {"/tenants/erp-iso-a/admin", "/tenants/erp-iso-b/admin"})
    void anItemStaysInsideItsTenant() {
        cafe("erp-iso-a");
        in("erp-iso-b").get("/api/doc/Item/LATTE").then().statusCode(404);
        in("erp-iso-b").get("/api/doc/Item").then().statusCode(200).body("$", hasSize(0));
        change("erp-iso-b", "Item", "LATTE", "{\"title\":\"Mine\"}").statusCode(404);
        create("erp-iso-b", "Item", milk("")).statusCode(422).body("details.field", containsInAnyOrder("group", "stock_unit"));   // the other tenant's
        cafe("erp-iso-b");   // the same codes again
        change("erp-iso-b", "Item", "LATTE", "{\"title\":\"Mine\"}").statusCode(200);
        in("erp-iso-a").get("/api/doc/Item/LATTE").then().statusCode(200).body("data.title", equalTo("Latte"));
    }

    // --- Languages ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/erp-vi/admin")
    void labelsNamesAndErrorsAreInVietnamese() {
        cafe("erp-vi");
        Map.of("Company", "Công ty", "Store", "Cửa hàng", "Warehouse", "Kho", "UoM", "Đơn vị tính", "ItemGroup", "Nhóm mặt hàng", "TaxCategory", "Loại thuế",
                "Item", "Mặt hàng", "ItemUnit", "Đơn vị quy đổi", "TaxCategoryRate", "Thuế suất áp dụng sau").forEach((doctype, label) ->
                in("erp-vi").header("Accept-Language", "vi").get("/api/doctype/" + doctype).then().statusCode(200).body("label", equalTo(label)));
        in("erp-vi").header("Accept-Language", "vi").get("/api/doctype/Company").then()
                .body("fields.find { it.name == 'tax_method' }.optionLabels", equalTo(Map.of("Deduction", "Khấu trừ", "Direct", "Trực tiếp")));

        Map<String, String> translated = Map.of("Item", "LATTE", "ItemGroup", "COFFEE", "UoM", "CUP");
        translated.forEach((doctype, name) -> {
            change("erp-vi", doctype, name, "{\"translations\":{\"vi\":{\"title\":\"Tên tiếng Việt\"}}}").statusCode(200);
            in("erp-vi").header("Accept-Language", "vi").get("/api/doc/" + doctype + "/" + name).then().body("data.title", equalTo("Tên tiếng Việt"));
            in("erp-vi").header("Accept-Language", "en").get("/api/doc/" + doctype + "/" + name).then().body("data.title", not(equalTo("Tên tiếng Việt")));
        });

        in("erp-vi").header("Accept-Language", "vi").body(milk(",\"sellable\":true,\"sale_price\":1000,\"units\":[{\"unit\":\"CARTON\",\"factor\":0}]"))
                .post("/api/doc/Item").then().statusCode(422)
                .body("errors", contains("trường 'tax_category' là bắt buộc với mặt hàng đang bán", "trường 'units[0].factor' phải là số lớn hơn 0 và không quá 1000000, tối đa 6 chữ số thập phân, không phải '0'"));
    }

    // --- Roles ---

    private static void reads(String tenant, String... doctypes) {
        for (String doctype : doctypes) in(tenant).get("/api/doc/" + doctype).then().statusCode(200);
    }

    private static void cannotRead(String tenant, String... doctypes) {
        for (String doctype : doctypes) {
            in(tenant).get("/api/doc/" + doctype).then().statusCode(403);
            in(tenant).get("/api/doc/" + doctype + "/x").then().statusCode(403);
        }
    }

    private static void cannotCreate(String tenant, String... doctypes) {
        for (String doctype : doctypes) create(tenant, doctype, "{}").statusCode(403);
    }

    /** A patch that would be valid for whoever may write, so only the permission can refuse it. */
    private static void cannotChange(String tenant, String... doctypes) {
        Map<String, String> names = Map.of("Store", "S1", "Warehouse", "W1", "UoM", "L", "ItemGroup", "COFFEE", "TaxCategory", "VAT8", "Item", "LATTE", "Company", "company");
        for (String doctype : doctypes) change(tenant, doctype, names.get(doctype), "{}").statusCode(403);
    }

    private void company(String tenant) {
        TenantContext.run(tenant, () -> store.insert("Company", Map.of("legal_name", "Mai", "tax_code", "1", "address", "x", "tax_method", "Direct"), "fixture"));
    }

    private static final String[] ALL = {"Company", "Store", "Warehouse", "UoM", "ItemGroup", "TaxCategory", "Item", "Customer", "Account"};

    @Test
    @TestSecurity(user = "u-cashier", roles = "/tenants/erp-cashier/cashier")
    void aCashierReadsTheMenuAndNothingElse() {
        cafe("erp-cashier");
        reads("erp-cashier", "Item", "ItemGroup", "UoM", "TaxCategory", "Store", "Company");
        cannotRead("erp-cashier", "Customer", "Account", "Warehouse");
        cannotCreate("erp-cashier", ALL);
        company("erp-cashier");
        cannotChange("erp-cashier", "Company", "Store", "Warehouse", "UoM", "ItemGroup", "TaxCategory", "Item");
        for (String hidden : List.of("Customer", "Account", "Warehouse")) {
            mcp("erp-cashier", "search_documents", "{\"doctype\":\"" + hidden + "\"}").body("result.isError", equalTo(true));
        }
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/erp-manager/store-manager")
    void aStoreManagerRunsTheMenuAndTheStores() {
        cafe("erp-manager");
        reads("erp-manager", "Company");
        create("erp-manager", "UoM", "{\"code\":\"KG\",\"title\":\"Kilogram\",\"allow_fractions\":true}").statusCode(201);
        create("erp-manager", "ItemGroup", "{\"code\":\"TEA\",\"title\":\"Tea\",\"sort_order\":2}").statusCode(201);
        create("erp-manager", "TaxCategory", "{\"code\":\"VAT10\",\"receipt_label\":\"VAT 10%\",\"rate_percent\":10}").statusCode(201);
        create("erp-manager", "Item", milk("")).statusCode(201);
        create("erp-manager", "Store", "{\"code\":\"S3\",\"title\":\"Store 3\",\"address\":\"x\"}").statusCode(201);
        create("erp-manager", "Warehouse", "{\"code\":\"W3\",\"title\":\"Warehouse 3\",\"store\":\"S3\"}").statusCode(201);
        change("erp-manager", "Store", "S3", "{\"default_warehouse\":\"W3\"}").statusCode(200);
        cannotCreate("erp-manager", "Company", "Customer", "Account");
        company("erp-manager");
        cannotChange("erp-manager", "Company");
        cannotRead("erp-manager", "Customer", "Account");
    }

    @Test
    @TestSecurity(user = "u-accountant", roles = "/tenants/erp-accountant/accountant")
    void anAccountantReadsEverythingAndKeepsTaxesRight() {
        cafe("erp-accountant");
        company("erp-accountant");
        reads("erp-accountant", ALL);
        change("erp-accountant", "TaxCategory", "VAT8", "{\"rate_percent\":10}").statusCode(200);
        change("erp-accountant", "Company", "company", "{\"tax_method\":\"Deduction\"}").statusCode(200);
        cannotChange("erp-accountant", "Store", "Warehouse", "UoM", "ItemGroup", "Item");
        cannotCreate("erp-accountant", "Company", "Store", "Warehouse", "UoM", "ItemGroup", "TaxCategory", "Item");
    }

    @Test
    @TestSecurity(user = "u-bot", roles = "/tenants/erp-bot/release-bot")
    void anAgentReadsTheMenuOnly() {
        cafe("erp-bot");
        reads("erp-bot", "Item", "ItemGroup", "UoM", "TaxCategory");
        cannotRead("erp-bot", "Company", "Store", "Warehouse", "Account");
        cannotCreate("erp-bot", "Company", "Store", "Warehouse", "UoM", "ItemGroup", "TaxCategory", "Item");
        company("erp-bot");
        cannotChange("erp-bot", "Company", "Store", "Warehouse", "UoM", "ItemGroup", "TaxCategory", "Item");
        mcp("erp-bot", "list_doctypes", "{}").body("result.isError", equalTo(false))
                .body("result.structuredContent.items.name", hasItems("Item", "ItemGroup", "UoM", "TaxCategory"))
                .body("result.structuredContent.items.findAll { it.name in ['Company', 'Store', 'Warehouse', 'Account', 'ItemUnit'] }", hasSize(0));
        mcp("erp-bot", "search_documents", "{\"doctype\":\"Item\"}").body("result.structuredContent.items[0].data.sale_price", equalTo(45000));
        mcp("erp-bot", "create_document", "{\"doctype\":\"Item\",\"data\":" + milk("") + "}").body("result.isError", equalTo(true));
    }

    // --- Boundaries ---

    @Test
    void theAppIsWrittenOnThePublicContractOnly() throws IOException {
        Pattern named = Pattern.compile("^import\\s+(?:static\\s+)?([\\w.*]+)|\\b(io\\.(?:astra|quarkus)\\.[\\w.]+)", Pattern.MULTILINE);
        List<String> foreign = new ArrayList<>();
        int sources = 0;
        try (Stream<Path> files = Files.walk(Path.of("../astra-apps/erp-core/src/main/java"))) {
            for (Path source : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                sources++;
                Matcher m = named.matcher(Files.readString(source));
                while (m.find()) {
                    String type = m.group(1) != null ? m.group(1) : m.group(2);
                    if (!type.matches("(io\\.astra\\.spi|io\\.astra\\.apps\\.erp|jakarta|java)(\\..*)?") && !type.equals("io.astra.erp")) foreign.add(source.getFileName() + ": " + type);
                }
            }
        }
        assertTrue(sources > 5, "found only " + sources + " sources");
        assertEquals(List.of(), foreign);
    }
}
