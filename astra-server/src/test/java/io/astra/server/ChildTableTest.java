package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Table fields: rows of a child DocType inside a document, held to the same rules as the document's own fields. */
@QuarkusTest
class ChildTableTest {

    @Inject DocumentStore store;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private static ValidatableResponse create(String tenant, String body) {
        return in(tenant).body(body).post("/api/doc/TestSheet").then();
    }

    private static List<Map<String, Object>> lines(String tenant, String name) {
        return in(tenant).get("/api/doc/TestSheet/" + name).then().statusCode(200).extract().path("data.lines");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-a/admin")
    void rowsGetDefaultsIdentifiersAndComputedCells() {
        create("ct-a", "{\"lines\":[{\"qty\":2,\"price\":15000},{\"qty\":0.35,\"price\":100000,\"size\":\"L\"}]}").statusCode(201)
                .body("data.lines", hasSize(2)).body("data.lines[0].size", equalTo("M")).body("data.lines[1].size", equalTo("L"))
                .body("data.lines[0].row_id", notNullValue()).body("data.lines[0].amount", equalTo(30000))
                .body("data.lines[1].amount", equalTo(35000)).body("data.total", equalTo(65000));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-b/admin")
    void anErrorNamesTheRowAndTheFieldInTheReadersLanguage() {
        String body = "{\"lines\":[{\"qty\":1},{\"qty\":1},{\"price\":10.5,\"size\":\"XL\",\"colour\":\"red\",\"ready_at\":\"2026-12-24T09:00\"}]}";
        create("ct-b", body).statusCode(422)
                .body("details.field", containsInAnyOrder("lines[2].qty", "lines[2].price", "lines[2].size", "lines[2].colour"))
                .body("details.code", containsInAnyOrder("doctype.field.required", "doctype.field.too-precise", "doctype.field.not-an-option", "doctype.field.unknown"))
                .body("errors", hasItem("field 'lines[2].qty' is required"));
        in("ct-b").header("Accept-Language", "vi").body(body).post("/api/doc/TestSheet").then().statusCode(422)
                .body("errors", hasItem("trường 'lines[2].qty' là bắt buộc"));
        create("ct-b", "{\"lines\":[{\"qty\":1,\"ready_at\":\"soon\"}]}").statusCode(422).body("details[0].field", equalTo("lines[0].ready_at"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-c/admin")
    void onlyListsOfRowsWithinTheLimitAreAccepted() {
        for (String empty : List.of("{}", "{\"lines\":[]}", "{\"lines\":null}")) {
            create("ct-c", empty).statusCode(422).body("details", hasSize(1)).body("details[0].code", equalTo("doctype.field.required")).body("details[0].field", equalTo("lines"));
        }
        for (String wrong : List.of("\"two\"", "{\"qty\":1}", "[1,2]", "[null]", "[[{\"qty\":1}]]")) {
            create("ct-c", "{\"lines\":" + wrong + "}").statusCode(422).body("details.code", equalTo(List.of("doctype.table.not-rows")));
        }
        String row = "{\"qty\":1}";
        create("ct-c", "{\"lines\":[" + String.join(",", IntStream.range(0, 501).mapToObj(i -> row).toList()) + "]}").statusCode(422)
                .body("details.code", equalTo(List.of("doctype.table.too-many-rows")));
        create("ct-c", "{\"lines\":[" + String.join(",", IntStream.range(0, 500).mapToObj(i -> row).toList()) + "]}").statusCode(201).body("data.lines", hasSize(500));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-d/admin")
    void rowsKeepTheirIdentityAndReadOnlyCellsAcrossEdits() {
        String name = create("ct-d", "{\"lines\":[{\"qty\":1,\"price\":10000},{\"qty\":2,\"price\":20000}]}").statusCode(201).extract().path("name");
        String url = "/api/doc/TestSheet/" + name;
        List<Map<String, Object>> read = in("ct-d").header("X-Astra-Timezone", "Asia/Ho_Chi_Minh").get(url).then()
                .body("data.lines[0].checked_at", equalTo("2026-12-24T10:00:00+07:00")).extract().path("data.lines");
        String first = read.get(0).get("row_id").toString();
        String second = read.get(1).get("row_id").toString();
        Object ticket = read.get(1).get("ticket");

        // Written back as read, reordered, with a new row in between
        Map<String, Object> changed = new LinkedHashMap<>(read.get(1));
        changed.put("qty", 3);
        in("ct-d").body(Map.of("lines", List.of(changed, Map.of("qty", 1, "price", 5000), read.get(0)))).put(url).then().statusCode(200)
                .body("data.lines[0].row_id", equalTo(second)).body("data.lines[0].amount", equalTo(60000)).body("data.lines[0].ticket", equalTo(ticket))
                .body("data.lines[1].row_id", not(equalTo(first))).body("data.lines[2].row_id", equalTo(first)).body("data.total", equalTo(75000));

        // A read-only cell that is left out stays as it was
        in("ct-d").body(Map.of("lines", List.of(Map.of("row_id", second, "qty", 4), Map.of("row_id", first, "qty", 1)))).put(url).then().statusCode(200)
                .body("data.lines[0].ticket", equalTo(ticket)).body("data.lines[1].ticket", equalTo(read.get(0).get("ticket")));

        // Read-only cells and identifiers cannot be invented
        in("ct-d").body(Map.of("lines", List.of(Map.of("row_id", first, "qty", 1, "amount", 1)))).put(url).then().statusCode(422)
                .body("details[0].code", equalTo("doctype.field.read-only")).body("details[0].field", equalTo("lines[0].amount"));
        in("ct-d").body(Map.of("lines", List.of(Map.of("qty", 1, "amount", 1)))).put(url).then().statusCode(422).body("details[0].code", equalTo("doctype.field.read-only"));
        in("ct-d").body(Map.of("lines", List.of(Map.of("row_id", "mine", "qty", 1)))).put(url).then().statusCode(422).body("details[0].code", equalTo("doctype.table.row-unknown"));
        in("ct-d").body(Map.of("lines", List.of(Map.of("row_id", first, "qty", 1), Map.of("row_id", first, "qty", 2)))).put(url).then().statusCode(422)
                .body("details[0].field", equalTo("lines[1].row_id"));
        create("ct-d", "{\"lines\":[{\"row_id\":\"mine\",\"qty\":1}]}").statusCode(422).body("details[0].code", equalTo("doctype.table.row-unknown"));

        // A row of one table is not a row of another; a patch without the table leaves it alone
        in("ct-d").body(Map.of("extras", List.of(Map.of("row_id", first, "qty", 1)))).put(url).then().statusCode(422).body("details[0].field", equalTo("extras[0].row_id"));
        in("ct-d").body(Map.of("gift", true)).put(url).then().statusCode(200).body("data.lines", hasSize(2));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-m/admin")
    void aRowThatAHookCopiedOrAddedCanBeWrittenBackAsRead() {
        String name = create("ct-m", "{\"note\":\"split\",\"lines\":[{\"qty\":1}]}").statusCode(201).body("data.lines", hasSize(3)).extract().path("name");
        List<Map<String, Object>> read = lines("ct-m", name);
        List<Object> ids = read.stream().map(r -> r.get("row_id")).toList();
        assertEquals(3, Set.copyOf(ids).size());
        assertEquals("VND", read.get(2).get("settled_in"));   // the hook left it empty: a reader sees the tenant's currency
        in("ct-m").body(Map.of("lines", read)).put("/api/doc/TestSheet/" + name).then().statusCode(200).body("data.lines.row_id", equalTo(ids));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-n/admin")
    void aSaveFromAnOlderReadIsRefusedWhenItNamesTheVersion() {
        String name = create("ct-n", "{\"lines\":[{\"qty\":1}]}").statusCode(201).body("version", equalTo(1)).extract().path("name");
        String url = "/api/doc/TestSheet/" + name;
        Map<String, Object> first = lines("ct-n", name).getFirst();
        in("ct-n").header("If-Match", "1").body(Map.of("lines", List.of(first, Map.of("qty", 2)))).put(url).then().statusCode(200).body("version", equalTo(2));
        for (String old : List.of("1", "\"1\"", "x")) {
            in("ct-n").header("If-Match", old).body(Map.of("lines", List.of(first))).put(url).then().statusCode(422).body("details[0].code", equalTo("doc.concurrent-modification"));
        }
        assertEquals(2, lines("ct-n", name).size());
        in("ct-n").header("If-Match", "\"2\"").body(Map.of("lines", List.of(first))).put(url).then().statusCode(200).body("data.lines", hasSize(1));
        in("ct-n").body(Map.of("gift", true)).put(url).then().statusCode(200);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-o/admin")
    void personalDataStaysMaskedAfterItsOverlayIsRemoved() {
        overlay("ct-o", "TestSheetLine", "fields: { add: [ { name: guest, type: Data, pii: true } ] }").statusCode(200);
        overlay("ct-o", "TestSheet", "fields: { add: [ { name: more, type: Table, options: TestSheetLine } ] }").statusCode(200);
        String name = create("ct-o", "{\"lines\":[{\"qty\":1,\"guest\":\"0901234567\"}],\"more\":[{\"qty\":1,\"phone\":\"0907654321\"}]}").statusCode(201).extract().path("name");
        for (String doctype : List.of("TestSheetLine", "TestSheet")) in("ct-o").delete("/api/overlay/" + doctype).then().statusCode(204);
        mcp("ct-o", "get_document", "{\"doctype\":\"TestSheet\",\"name\":\"" + name + "\"}")
                .body("result.isError", equalTo(false)).body("result.structuredContent.data.lines[0].qty", equalTo(1))
                .body("result.structuredContent.data.lines[0].row_id", not(containsString("*")))
                .body("result.content[0].text", not(containsString("0901234567"))).body("result.content[0].text", not(containsString("0907654321")));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-e/admin")
    void twoEditorsCannotOverwriteEachOthersRows() {
        String name = create("ct-e", "{\"lines\":[{\"qty\":1}]}").statusCode(201).extract().path("name");
        TenantContext.run("ct-e", () -> assertThrows(DocValidationException.class, () -> store.update("TestSheet", name, Map.of("lines", List.of(Map.of("qty", 2))), null,
                stored -> otherEditor(name))));
        assertEquals(9, lines("ct-e", name).getFirst().get("qty"));
    }

    /** Another transaction that commits between the read and the write of the first. */
    private void otherEditor(String name) {
        Thread other = Thread.ofVirtual().start(() -> TenantContext.run("ct-e", () -> store.update("TestSheet", name, Map.of("lines", List.of(Map.of("qty", 9))))));
        try {
            other.join();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @TestSecurity(user = "u-admin", roles = {"/tenants/ct-f/admin", "/tenants/ct-g/admin"})
    void aLinkInARowStaysInsideTheTenant() {
        ExpressFixtures.tenant(store, "ct-f");
        create("ct-f", "{\"lines\":[{\"qty\":1,\"customer\":\"C001\"},{\"qty\":2,\"customer\":\"C001\"}]}").statusCode(201);
        create("ct-g", "{\"lines\":[{\"qty\":1},{\"qty\":1,\"customer\":\"C001\"}]}").statusCode(422)
                .body("details", hasSize(1)).body("details[0].code", equalTo("doc.link.not-found")).body("details[0].field", equalTo("lines[1].customer"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-h/admin")
    void amountsInARowUseItsOwnCurrencyOrTheDocuments() {
        create("ct-h", "{\"currency\":\"USD\",\"lines\":[{\"qty\":1,\"price\":1.25,\"fee\":0.5}]}").statusCode(422)
                .body("details.field", equalTo(List.of("lines[0].fee")));   // the row names no currency: the tenant's, VND
        String name = create("ct-h", "{\"currency\":\"USD\",\"lines\":[{\"qty\":3,\"price\":1.25,\"fee\":0.125,\"fee_currency\":\"KWD\"}]}").statusCode(201)
                .body("data.lines[0].amount", equalTo(3.75f)).extract().path("name");
        TenantContext.run("ct-h", () -> {
            Document.Row row = store.get("TestSheet", name).orElseThrow().rows("lines").getFirst();
            assertEquals("USD", row.money("price").currency().getCurrencyCode());
            assertEquals("KWD", row.money("fee").currency().getCurrencyCode());
        });
        create("ct-h", "{\"currency\":\"XXX\",\"lines\":[{\"qty\":1,\"price\":1.25}]}").statusCode(422)
                .body("details.field", equalTo(List.of("currency")));       // said once, not again in every row
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-i/admin")
    void submittedRowsAreFixedAndAnAmendmentComputesThemAgain() {
        String name = create("ct-i", "{\"gift\":true,\"lines\":[{\"qty\":1,\"price\":10000}]}").statusCode(201).extract().path("name");
        String url = "/api/doc/TestSheet/" + name;
        in("ct-i").post(url + "/submit").then().statusCode(200).body("data.lines", hasSize(2))
                .body("data.lines[1].row_id", notNullValue()).body("data.lines[1].size", equalTo("M")).body("data.lines[1].amount", nullValue());
        in("ct-i").body(Map.of("lines", List.of(Map.of("qty", 5)))).put(url).then().statusCode(422);
        in("ct-i").post(url + "/cancel").then().statusCode(200);
        Object ticket = lines("ct-i", name).getFirst().get("ticket");
        in("ct-i").post(url + "/amend").then().statusCode(201).body("data.lines", hasSize(2))
                .body("data.lines[0].ticket", notNullValue()).body("data.lines[0].ticket", not(equalTo(ticket)))
                .body("data.lines[0].amount", equalTo(10000)).body("data.lines[1].amount", equalTo(0)).body("data.total", equalTo(10000));
        in("ct-i").get(url).then().body("data.lines[1].amount", nullValue());   // the cancelled original is untouched
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-j/admin")
    void aChildDocTypeHasNoDocumentsOfItsOwn() {
        in("ct-j").get("/api/doc/TestSheetLine").then().statusCode(403);
        in("ct-j").get("/api/doc/TestSheetLine/x").then().statusCode(403);
        in("ct-j").body("{\"qty\":1}").post("/api/doc/TestSheetLine").then().statusCode(403);
        TenantContext.run("ct-j", () -> assertThrows(DocValidationException.class, () -> store.insert("TestSheetLine", Map.of("qty", 1), "u-admin")));
        in("ct-j").header("Accept-Language", "vi").get("/api/doctype/TestSheetLine").then().statusCode(200).body("kind", equalTo("child"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-k/admin")
    void agentsSeeWhatARowHoldsAndNotThePersonalDataInIt() {
        create("ct-k", "{\"lines\":[{\"qty\":1,\"phone\":\"0901234567\"}],\"extras\":[{\"qty\":1,\"phone\":\"0907654321\"}]}").statusCode(201)
                .body("data.lines[0].phone", equalTo("0901234567"));
        mcp("ct-k", "search_documents", "{\"doctype\":\"TestSheet\"}")
                .body("result.structuredContent.items[0].data.lines[0].phone", equalTo("*******567"))
                .body("result.structuredContent.items[0].data.extras[0].phone", equalTo("*******321"))
                .body("result.structuredContent.items[0].data.lines[0].qty", equalTo(1))
                .body("result.content[0].text", not(containsString("0901234567")));
        mcp("ct-k", "list_doctypes", "{}")
                .body("result.structuredContent.items.name", not(hasItem("TestSheetLine")))
                .body("result.structuredContent.items.find { it.name == 'TestSheet' }.fields.find { it.name == 'lines' }.rows.find { it.name == 'phone' }.pii", equalTo(true));
        mcp("ct-k", "create_document", "{\"doctype\":\"TestSheet\",\"data\":{\"lines\":[{\"qty\":4,\"price\":1000}]}}")
                .body("result.isError", equalTo(false)).body("result.structuredContent.data.total", equalTo(4000));
    }

    private static ValidatableResponse mcp(String tenant, String tool, String arguments) {
        return in(tenant).header("Accept", "application/json, text/event-stream")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}")
                .post("/mcp").then().statusCode(200);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ct-l/admin")
    void anOverlayMayAddAColumnButNotChangeWhatRowsAre() {
        overlay("ct-l", "TestSheetLine", "fields: { add: [ { name: topping, type: Data, required: true } ] }").statusCode(200);
        create("ct-l", "{\"lines\":[{\"qty\":1}]}").statusCode(422).body("details[0].field", equalTo("lines[0].topping"));
        create("ct-l", "{\"lines\":[{\"qty\":1,\"topping\":\"pearl\"}]}").statusCode(201).body("data.lines[0].topping", equalTo("pearl"));
        overlay("ct-l", "TestSheetLine", "fields: { add: [ { name: file, type: Attach } ] }").statusCode(422).body("details[0].code", equalTo("doctype.child.field"));
        overlay("ct-l", "TestSheetLine", "fields: { add: [ { name: tip, type: Currency, currency-field: nowhere } ] }").statusCode(422).body("details[0].code", equalTo("doctype.table.currency-field"));
        overlay("ct-l", "TestSheetLine", "fields: { add: [ { name: currency, type: CurrencyCode } ] }").statusCode(422).body("details[0].code", equalTo("overlay.field.currency"));
        overlay("ct-l", "TestSheet", "fields: { modify: [ { name: lines, options: Customer } ] }").statusCode(422).body("details[0].code", equalTo("overlay.property.fixed"));
        overlay("ct-l", "TestSheet", "fields: { add: [ { name: more, type: Table, options: Customer } ] }").statusCode(422).body("details[0].code", equalTo("doctype.table.not-a-child"));
        overlay("ct-l", "TestSheet", "fields: { add: [ { name: line, type: Link, options: TestSheetLine } ] }").statusCode(422).body("details[0].code", equalTo("doctype.link.child"));
        overlay("ct-l", "TestSheet", "fields: { add: [ { name: more, type: Table, options: TestSheetLine } ] }").statusCode(200);
        create("ct-l", "{\"lines\":[{\"qty\":1,\"topping\":\"pearl\"}],\"more\":[{\"topping\":\"jelly\"}]}").statusCode(422).body("details[0].field", equalTo("more[0].qty"));
    }

    private static ValidatableResponse overlay(String tenant, String doctype, String yaml) {
        return given().header("X-Astra-Tenant", tenant).contentType("text/plain").body(yaml).put("/api/overlay/" + doctype).then();
    }

    @Test
    void aChildDocTypeDeclaresOnlyWhatRowsCanHave() {
        FieldDefinition plain = field("qty", FieldType.INT, false, List.of());
        assertThrows(InvalidArgumentException.class, () -> child(true, DocTypeDefinition.Naming.AUTO, plain));
        assertThrows(InvalidArgumentException.class, () -> child(false, new DocTypeDefinition.Naming("qty", null), plain));
        assertThrows(InvalidArgumentException.class, () -> child(false, DocTypeDefinition.Naming.AUTO, field("row_id", FieldType.DATA, false, List.of())));
        assertThrows(InvalidArgumentException.class, () -> child(false, DocTypeDefinition.Naming.AUTO, field("qty", FieldType.INT, true, List.of())));
        assertThrows(InvalidArgumentException.class, () -> child(false, DocTypeDefinition.Naming.AUTO, field("more", FieldType.TABLE, false, List.of("TestSheetLine"))));
        assertThrows(InvalidArgumentException.class, () -> field("lines", FieldType.TABLE, false, List.of()));
        assertEquals(1, child(false, DocTypeDefinition.Naming.AUTO, plain).fields().size());
    }

    private static FieldDefinition field(String name, FieldType type, boolean projected, List<String> options) {
        return new FieldDefinition(name, type, null, false, false, false, projected, options, null, false);
    }

    private static DocTypeDefinition child(boolean submittable, DocTypeDefinition.Naming naming, FieldDefinition... fields) {
        return new DocTypeDefinition("Row", "test", "child", submittable, naming, new ArrayList<>(List.of(fields)), List.of(), false, false);
    }
}
