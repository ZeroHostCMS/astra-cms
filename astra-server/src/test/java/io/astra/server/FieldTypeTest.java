package io.astra.server;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.store.DocumentStore;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Check, Int and Float fields hold what their type says, whoever writes them; wrong values from before that rule may stay. */
@QuarkusTest
class FieldTypeTest {

    /** Generous for a busy machine, and far less than writing out sixty million digits takes. */
    private static final Duration SOON = Duration.ofSeconds(20);

    @Inject DocumentStore store;
    @Inject AgroalDataSource dataSource;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    /** A sheet with one good row and {@code fields} beside it. */
    private static ValidatableResponse sheet(String tenant, String fields) {
        return in(tenant).body("{\"lines\":[{\"qty\":1}]," + fields + "}").post("/api/doc/TestSheet").then();
    }

    private static ValidatableResponse row(String tenant, String qty) {
        return in(tenant).body("{\"lines\":[{\"qty\":" + qty + "}]}").post("/api/doc/TestSheet").then();
    }

    private static ValidatableResponse change(String tenant, String name, String patch) {
        return in(tenant).body(patch).put("/api/doc/TestSheet/" + name).then();
    }

    private static ValidatableResponse overlay(String tenant, String doctype, String yaml) {
        return given().header("X-Astra-Tenant", tenant).contentType("text/plain").body(yaml).put("/api/overlay/" + doctype).then();
    }

    /** Merges {@code json} into a stored sheet behind the kernel's back, as the tenant and with the application's role. */
    private void stored(String tenant, String name, String json) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement bind = c.prepareStatement("SELECT set_config('astra.tenant', ?, true)");
                 PreparedStatement ps = c.prepareStatement("UPDATE astra_doc SET data = data || ?::jsonb WHERE doctype = 'TestSheet' AND name = ?")) {
                bind.setString(1, tenant);
                bind.execute();
                ps.setString(1, json);
                ps.setString(2, name);
                assertEquals(1, ps.executeUpdate());
            }
            c.commit();
        }
    }

    // --- What each type accepts ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-check/admin")
    void aCheckIsTrueOrFalseOrEmpty() {
        for (String value : List.of("true", "false")) sheet("ft-check", "\"gift\":" + value).statusCode(201).body("data.gift", equalTo(Boolean.valueOf(value)));
        sheet("ft-check", "\"gift\":null").statusCode(201).body("data.gift", nullValue());
        sheet("ft-check", "\"gift\":\"\"").statusCode(201).body("data.gift", equalTo(""));
        for (String value : List.of("\"yes\"", "\"true\"", "\"false\"", "1", "0", "[true]", "{}")) {
            sheet("ft-check", "\"gift\":" + value).statusCode(422)
                    .body("details.code", contains("doctype.field.not-a-boolean")).body("details.field", contains("gift"));
        }
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-int/admin")
    void anIntIsAWholeNumberThatFitsALong() {
        for (String value : List.of("0", "-7", "9223372036854775807", "-9223372036854775808")) {
            String name = sheet("ft-int", "\"boxes\":" + value).statusCode(201).extract().path("name");
            assertEquals(value, storedText("ft-int", name));
        }
        // One spelling for a whole number, so that a cast to bigint and a filter find it
        for (Map.Entry<String, String> e : Map.of("3.0", "3", "1e3", "1000", "-0.0", "0").entrySet()) {
            String name = sheet("ft-int", "\"boxes\":" + e.getKey()).statusCode(201).extract().path("name");
            assertEquals(e.getValue(), storedText("ft-int", name));
        }
        for (String empty : List.of("null", "\"\"")) sheet("ft-int", "\"boxes\":" + empty).statusCode(201);
        for (String value : List.of("3.5", "\"3\"", "\"abc\"", "true", "[3]", "9223372036854775808", "1e19", "1e300", "1e-300", "1e60000000")) {
            assertTimeoutPreemptively(SOON, () -> sheet("ft-int", "\"boxes\":" + value).statusCode(422)
                    .body("details.code", contains("doctype.field.not-an-integer")).body("details.field", contains("boxes")));
        }
    }

    private String storedText(String tenant, String name) {
        return TenantContext.call(tenant, () -> store.get("TestSheet", name).orElseThrow().getString("boxes"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-float/admin")
    void aFloatIsAFiniteDecimalKeptAsItWasGiven() {
        row("ft-float", "0.35").statusCode(201).body("data.lines[0].qty", equalTo(0.35f));
        row("ft-float", "99999999999999").statusCode(201).body("data.lines[0].qty", equalTo(99999999999999L));
        for (String text : List.of("0.12345678901234567890123", "12", "-1.50", "1e5", "+2", ".5")) {
            row("ft-float", "\"" + text + "\"").statusCode(201).body("data.lines[0].qty", equalTo(text));
        }
        for (String value : List.of("\"abc\"", "\"1,5\"", "\" 5\"", "\"NaN\"", "\"Infinity\"", "\"0x10\"", "\"1d\"", "\"١٢\"", "true", "[1]", "{}", "1e400", "-1e400",
                "\"" + "1".repeat(200_000) + "\"")) {
            assertTimeoutPreemptively(SOON, () -> row("ft-float", value).statusCode(422)
                    .body("details.code", contains("doctype.field.not-a-number")).body("details.field", contains("lines[0].qty")));
        }
        for (String value : List.of("100000000000000", "1e300", "\"1e14\"", "\"1e60000000\"", "\"-1e60000000\"", "\"1e-60000000\"", "\"1e-101\"")) {
            assertTimeoutPreemptively(SOON, () -> row("ft-float", value).statusCode(422)
                    .body("details.code", contains("doctype.field.number-out-of-range")).body("details.field", contains("lines[0].qty")));
        }
        for (String empty : List.of("null", "\"\"", "\" \"")) {   // still required, and said once
            row("ft-float", empty).statusCode(422).body("details.code", contains("doctype.field.required"));
        }
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-java/admin")
    void valuesFromJavaAreHeldToTheSameRules() {
        TenantContext.run("ft-java", () -> {
            for (Object qty : List.of(Double.NaN, Double.POSITIVE_INFINITY, new BigDecimal("1e60000000"))) {
                assertTimeoutPreemptively(SOON, () -> TenantContext.run("ft-java", () ->
                        assertThrows(DocValidationException.class, () -> store.insert("TestSheet", Map.of("lines", List.of(Map.of("qty", qty))), "u-admin"))));
            }
            BigDecimal exact = new BigDecimal("0.125");
            Document saved = store.insert("TestSheet", Map.of("boxes", new BigDecimal("4.00"), "lines", List.of(Map.of("qty", exact))), "u-admin");
            assertEquals("4", saved.getString("boxes"));
            assertEquals("0.125", saved.rows("lines").getFirst().getString("qty"));
        });
    }

    // --- Where the rules apply ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-rows/admin")
    void everyWrongValueIsNamedInTheReadersLanguage() {
        String body = "{\"gift\":\"yes\",\"boxes\":1.5,\"lines\":[{\"qty\":1},{\"qty\":2},{\"qty\":\"two\"}],\"extras\":[{\"qty\":false}]}";
        in("ft-rows").body(body).post("/api/doc/TestSheet").then().statusCode(422)
                .body("details.field", contains("gift", "boxes", "lines[2].qty", "extras[0].qty"));
        in("ft-rows").header("Accept-Language", "vi").body(body).post("/api/doc/TestSheet").then().statusCode(422)
                .body("errors[2]", equalTo("trường 'lines[2].qty' phải là một số, ví dụ 12.5, không phải 'two'"));
        in("ft-rows").header("Accept", "application/json, text/event-stream")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"create_document\",\"arguments\":"
                        + "{\"doctype\":\"TestSheet\",\"data\":{\"gift\":\"yes\",\"lines\":[{\"qty\":1}]}}}}")
                .post("/mcp").then().statusCode(200).body("result.isError", equalTo(true));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-over/admin")
    void overlayFieldsAndDefaultsFollowTheirType() {
        overlay("ft-over", "TestSheet", "fields: { add: [ { name: wrapped, type: Check, default: false }, { name: guests, type: Int, default: 2 } ], modify: [ { name: boxes, default: 1 } ] }").statusCode(200);
        overlay("ft-over", "TestSheetLine", "fields: { add: [ { name: weight, type: Float, default: \"0.10\" } ] }").statusCode(200);
        sheet("ft-over", "\"gift\":true").statusCode(201).body("data.wrapped", equalTo(false)).body("data.guests", equalTo(2)).body("data.boxes", equalTo(1))
                .body("data.lines[0].weight", equalTo("0.10"));
        sheet("ft-over", "\"wrapped\":\"no\",\"guests\":\"2\"").statusCode(422)
                .body("details.code", contains("doctype.field.not-a-boolean", "doctype.field.not-an-integer"));
        in("ft-over").body("{\"lines\":[{\"qty\":1,\"weight\":\"heavy\"}]}").post("/api/doc/TestSheet").then().statusCode(422)
                .body("details.field", contains("lines[0].weight"));

        for (String wrong : List.of("add: [ { name: hot, type: Check, default: \"yes\" } ]", "add: [ { name: hot, type: Int, default: 1.5 } ]",
                "add: [ { name: hot, type: Float, default: much } ]", "modify: [ { name: gift, default: 1 } ]", "modify: [ { name: boxes, default: \"3\" } ]")) {
            overlay("ft-over", "TestSheet", "fields: { " + wrong + " }").statusCode(422).body("details.code", contains("doctype.field.definition-invalid"));
        }
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-hook/admin")
    void whatAHookOrAJobSetsIsCheckedToo() {
        sheet("ft-hook", "\"note\":\"beforeSave\"").statusCode(422)
                .body("details.code", contains("doctype.field.not-an-integer")).body("details.field", contains("line_count"));
        String draft = sheet("ft-hook", "\"note\":\"x\"").statusCode(201).extract().path("name");
        change("ft-hook", draft, "{\"note\":\"beforeSave\"}").statusCode(422).body("details.field", contains("line_count"));

        String submitting = sheet("ft-hook", "\"note\":\"onSubmit\"").statusCode(201).extract().path("name");
        in("ft-hook").post("/api/doc/TestSheet/" + submitting + "/submit").then().statusCode(422).body("details.field", contains("line_count"));
        String cancelling = sheet("ft-hook", "\"note\":\"onCancel\"").statusCode(201).extract().path("name");
        in("ft-hook").post("/api/doc/TestSheet/" + cancelling + "/submit").then().statusCode(200);
        in("ft-hook").post("/api/doc/TestSheet/" + cancelling + "/cancel").then().statusCode(422).body("details.field", contains("line_count"));
        in("ft-hook").get("/api/doc/TestSheet/" + cancelling).then().body("docstatus", equalTo(1));

        TenantContext.run("ft-hook", () -> {
            int version = store.get("TestSheet", draft).orElseThrow().version();
            assertThrows(DocValidationException.class, () -> store.updateSystemFields("TestSheet", draft, version, Map.of("line_count", "many")));
            assertEquals("3", store.updateSystemFields("TestSheet", draft, version, Map.of("line_count", 3.0)).orElseThrow().getString("line_count"));
        });
    }

    // --- Overlays from before the rule ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-oldover/admin")
    void anOldOverlayWithAWrongDefaultLosesOnlyThatDefault() throws Exception {
        String yaml = "fields: { add: [ { name: wrapped, type: Check, default: \"yes\" }, { name: guests, type: Int, required: true, default: 1.5 }, { name: table_no, type: Data, default: T1 } ], "
                + "modify: [ { name: boxes, default: many }, { name: note, required: true } ] }";
        overlay("ft-oldover", "TestSheet", yaml).statusCode(422);
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement bind = c.prepareStatement("SELECT set_config('astra.tenant', 'ft-oldover', true)");
                 PreparedStatement ps = c.prepareStatement("INSERT INTO astra_overlay (tenant_id, doctype, yaml, updated_by) VALUES ('ft-oldover', 'TestSheet', ?, 'older')")) {
                bind.execute();
                ps.setString(1, yaml);
                assertEquals(1, ps.executeUpdate());
            }
            c.commit();
        }
        long deadline = System.nanoTime() + SOON.toNanos();   // another writer's overlay is seen when the cached one expires
        while (System.nanoTime() < deadline && !in("ft-oldover").get("/api/doctype/TestSheet").then().extract().<List<String>>path("fields.name").contains("guests")) Thread.sleep(200);

        sheet("ft-oldover", "\"boxes\":1").statusCode(422).body("details.code", contains("doctype.field.required", "doctype.field.required"))
                .body("details.field", contains("note", "guests"));
        String name = sheet("ft-oldover", "\"note\":\"x\",\"guests\":2").statusCode(201).body("data.table_no", equalTo("T1"))
                .body("data.wrapped", nullValue()).body("data.boxes", nullValue()).extract().path("name");
        change("ft-oldover", name, "{\"guests\":3,\"wrapped\":true}").statusCode(200);
        change("ft-oldover", name, "{\"guests\":\"3\"}").statusCode(422).body("details.code", contains("doctype.field.not-an-integer"));
        in("ft-oldover").queryParam("guests", "3").get("/api/doc/TestSheet").then().statusCode(200).body("name", contains(name));
        String url = "/api/doc/TestSheet/" + name;
        in("ft-oldover").post(url + "/submit").then().statusCode(200);
        in("ft-oldover").post(url + "/cancel").then().statusCode(200);
        in("ft-oldover").post(url + "/amend").then().statusCode(201).body("data.guests", equalTo(3)).body("data.wrapped", equalTo(true));
    }

    // --- Text that PostgreSQL cannot store ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-nul/admin")
    void textWithANulCharacterIsRefusedWhereverItIs() {
        overlay("ft-nul", "TestSheet", "fields: { add: [ { name: extra, type: JSON } ] }").statusCode(200);
        overlay("ft-nul", "TestSheetLine", "fields: { add: [ { name: remark, type: Data } ] }").statusCode(200);
        String nul = "\\u0000";
        for (String extra : List.of("\"a" + nul + "\"", "[1,[\"" + nul + "\"]]", "{\"a\":{\"b\":\"" + nul + "c\"}}", "{\"a\":[{\"k" + nul + "\":1}]}")) {
            sheet("ft-nul", "\"extra\":" + extra).statusCode(422).body("details.code", contains("doctype.field.null-character")).body("details.field", contains("extra"));
        }
        in("ft-nul").body("{\"note\":\"a" + nul + "b\",\"lines\":[{\"qty\":1},{\"qty\":1,\"remark\":\"" + nul + "\"}]}").post("/api/doc/TestSheet").then().statusCode(422)
                .body("details.code", contains("doctype.field.null-character", "doctype.field.null-character")).body("details.field", contains("note", "lines[1].remark"));
        // One problem for a field, not two; and a name that is no field is unknown
        in("ft-nul").body("{\"boxes\":\"" + nul + "\",\"od" + nul + "d\":1,\"lines\":[{\"qty\":\"1" + nul + "\",\"size\":\"M" + nul + "\"}]}").post("/api/doc/TestSheet").then().statusCode(422)
                .body("details.code", containsInAnyOrder("doctype.field.unknown", "doctype.field.not-an-option", "doctype.field.not-an-integer", "doctype.field.not-a-number"));
        String name = sheet("ft-nul", "\"note\":\"x\"").statusCode(201).extract().path("name");
        in("ft-nul").header("Accept-Language", "vi").body("{\"note\":\"" + nul + "\"}").put("/api/doc/TestSheet/" + name).then().statusCode(422)
                .body("errors", contains("trường 'note' chứa ký tự U+0000, không lưu được"));
        for (String body : List.of("{\"headline\":\"a\",\"translations\":{\"vi\":{\"headline\":\"" + nul + "\"}}}", "{\"headline\":\"" + nul + "\"}")) {
            in("ft-nul").body(body).post("/api/doc/TestNotice").then().statusCode(422).body("details.code", contains("doctype.field.null-character")).body("details.field", contains("headline"));
        }
    }

    // --- Documents from before the rule ---

    /** A sheet whose stored values are wrong in the document and in its second row; its rows carry overlay fields no hook reads. */
    private String older(String tenant) throws Exception {
        overlay(tenant, "TestSheetLine", "fields: { add: [ { name: weight, type: Float }, { name: hot, type: Check } ] }").statusCode(200);
        String name = in(tenant).body("{\"lines\":[{\"qty\":1},{\"qty\":2}]}").post("/api/doc/TestSheet").then().statusCode(201).extract().path("name");
        List<Map<String, Object>> lines = lines(tenant, name);
        stored(tenant, name, "{\"gift\":\"yes\",\"boxes\":3.5,\"line_count\":\"many\",\"lines\":[{\"row_id\":\"" + lines.get(0).get("row_id") + "\",\"qty\":1},"
                + "{\"row_id\":\"" + lines.get(1).get("row_id") + "\",\"qty\":2,\"weight\":\"abc\",\"hot\":\"no\"}]}");
        return name;
    }

    private static List<Map<String, Object>> lines(String tenant, String name) {
        return in(tenant).get("/api/doc/TestSheet/" + name).then().statusCode(200).extract().path("data.lines");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-old/admin")
    void anOldWrongValueStaysUntilSomebodyChangesIt() throws Exception {
        String name = older("ft-old");
        in("ft-old").get("/api/doc/TestSheet/" + name).then().statusCode(200).body("data.gift", equalTo("yes")).body("data.lines[1].weight", equalTo("abc"));
        change("ft-old", name, "{\"note\":\"edited\"}").statusCode(200).body("data.gift", equalTo("yes")).body("data.boxes", equalTo(3.5f));
        change("ft-old", name, "{\"gift\":\"yes\",\"boxes\":3.5}").statusCode(200);   // sent back as it was read

        change("ft-old", name, "{\"gift\":\"no\"}").statusCode(422).body("details.field", contains("gift"));
        change("ft-old", name, "{\"boxes\":4.5}").statusCode(422).body("details.field", contains("boxes"));
        change("ft-old", name, "{\"gift\":true}").statusCode(200);
        change("ft-old", name, "{\"gift\":\"yes\"}").statusCode(422).body("details.field", contains("gift"));   // corrected once, corrected for good
        TenantContext.run("ft-old", () -> {
            int version = store.get("TestSheet", name).orElseThrow().version();
            assertTrue(store.updateSystemFields("TestSheet", name, version, Map.of("line_count", "many")).isPresent());
            assertThrows(DocValidationException.class, () -> store.updateSystemFields("TestSheet", name, version + 1, Map.of("line_count", "few")));
        });
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-oldrow/admin")
    void anOldWrongValueInARowBelongsToThatRow() throws Exception {
        String name = older("ft-oldrow");
        List<Map<String, Object>> read = lines("ft-oldrow", name);
        Map<String, Object> good = read.get(0);
        Map<String, Object> bad = read.get(1);
        // The row moves, another comes before it, and one of its other cells changes
        Map<String, Object> edited = new LinkedHashMap<>(bad);
        edited.put("qty", 5);
        in("ft-oldrow").body(Map.of("lines", List.of(edited, Map.of("qty", 7), good))).put("/api/doc/TestSheet/" + name).then().statusCode(200)
                .body("data.lines", hasSize(3)).body("data.lines[0].weight", equalTo("abc")).body("data.lines[0].hot", equalTo("no"));

        Map<String, Object> changed = new LinkedHashMap<>(bad);
        changed.put("weight", "abd");
        in("ft-oldrow").body(Map.of("lines", List.of(good, changed))).put("/api/doc/TestSheet/" + name).then().statusCode(422)
                .body("details.field", contains("lines[1].weight"));
        Map<String, Object> copied = new LinkedHashMap<>(good);
        copied.put("weight", "abc");
        in("ft-oldrow").body(Map.of("lines", List.of(copied, bad))).put("/api/doc/TestSheet/" + name).then().statusCode(422)
                .body("details.field", contains("lines[0].weight"));
        in("ft-oldrow").body(Map.of("lines", List.of(Map.of("qty", 1, "weight", "abc")))).put("/api/doc/TestSheet/" + name).then().statusCode(422)
                .body("details.field", contains("lines[0].weight"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-browser/admin")
    void anOldLargeNumberMayComeBackAsABrowserWritesIt() throws Exception {
        String name = older("ft-browser");
        String first = (String) lines("ft-browser", name).get(0).get("row_id");
        String second = (String) lines("ft-browser", name).get(1).get("row_id");
        String rows = "{\"boxes\":%s,\"lines\":[{\"row_id\":\"" + first + "\",\"qty\":%s,\"weight\":%s},{\"row_id\":\"" + second + "\",\"qty\":%s}]}";
        stored("ft-browser", name, rows.formatted("12345678901234567890123", "1e21", "123456789012345678", 2));
        change("ft-browser", name, rows.formatted("1.2345678901234568e+22", "1e+21", "123456789012345680", 5)).statusCode(200).body("data.lines[1].qty", equalTo(5));
        TenantContext.run("ft-browser", () -> {   // the digits the browser rounded away are still there
            Document kept = store.get("TestSheet", name).orElseThrow();
            assertEquals("12345678901234567890123", kept.getString("boxes"));
            assertEquals("123456789012345678", kept.rows("lines").getFirst().getString("weight"));
        });
        change("ft-browser", name, rows.formatted("1.2345678901234568e+22", "1e+21", "123456789012345700", 5)).statusCode(422)
                .body("details.field", contains("lines[0].weight"));
        change("ft-browser", name, rows.formatted("1.2345678901234568e+22", "2e+21", "123456789012345680", "1e+21")).statusCode(422)
                .body("details.field", contains("lines[0].qty", "lines[1].qty"));
        change("ft-browser", name, rows.formatted("1e400", "1e+21", "123456789012345680", 5)).statusCode(422).body("details.field", contains("boxes"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-cell/admin")
    void aReadOnlyCellIsComparedAsANumberAndTakesNoInfinity() throws Exception {
        String name = row("ft-cell", "1").statusCode(201).extract().path("name");
        String cells = "{\"lines\":[{\"row_id\":\"" + lines("ft-cell", name).getFirst().get("row_id") + "\",\"qty\":%s,\"weighed\":%s}]}";
        stored("ft-cell", name, cells.formatted(1, "123456789012345678"));
        change("ft-cell", name, cells.formatted(2, "123456789012345680")).statusCode(200);
        assertEquals("123456789012345678", TenantContext.call("ft-cell", () -> store.get("TestSheet", name).orElseThrow().rows("lines").getFirst().getString("weighed")));
        for (String value : List.of("1e400", "-1e400", "7")) {
            change("ft-cell", name, cells.formatted(3, value)).statusCode(422)
                    .body("details.code", contains("doctype.field.read-only")).body("details.field", contains("lines[0].weighed"));
        }
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-oldlife/admin")
    void anOldWrongValueDoesNotStopTheLifecycle() throws Exception {
        String url = "/api/doc/TestSheet/" + older("ft-oldlife");
        in("ft-oldlife").post(url + "/submit").then().statusCode(200).body("data.lines[1].weight", equalTo("abc"));
        in("ft-oldlife").post(url + "/cancel").then().statusCode(200).body("docstatus", equalTo(2));
        String revision = in("ft-oldlife").post(url + "/amend").then().statusCode(201).body("data.gift", equalTo("yes"))
                .body("data.lines[1].weight", equalTo("abc")).extract().path("name");
        change("ft-oldlife", revision, "{\"boxes\":\"4\"}").statusCode(422).body("details.field", contains("boxes"));
    }

    // --- Filters ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-filter/admin")
    void aFilterOfTheWrongTypeIsRefused() {
        sheet("ft-filter", "\"gift\":true,\"boxes\":3").statusCode(201);
        for (Map.Entry<String, String> e : Map.of("gift", "maybe", "boxes", "3.5").entrySet()) {
            in("ft-filter").queryParam(e.getKey(), e.getValue()).get("/api/doc/TestSheet").then().statusCode(422)
                    .body("details.code", contains("doctype.filter.wrong-type")).body("details.field", contains(e.getKey()));
        }
        for (String value : List.of("abc", "9223372036854775808", "1e60000000", "1e-60000000")) {
            assertTimeoutPreemptively(SOON, () -> in("ft-filter").queryParam("boxes", value).get("/api/doc/TestSheet").then().statusCode(422)
                    .body("details.code", contains("doctype.filter.wrong-type")));
        }
        in("ft-filter").queryParam("weight_kg", "heavy").get("/api/doc/CustomerOrder").then().statusCode(422).body("details.code", contains("doctype.filter.wrong-type"));
        for (String value : List.of("true", "yes", "1")) in("ft-filter").queryParam("gift", value).get("/api/doc/TestSheet").then().statusCode(200).body("$", hasSize(1));
        for (String value : List.of("3", "3.0")) in("ft-filter").queryParam("boxes", value).get("/api/doc/TestSheet").then().statusCode(200).body("$", hasSize(1));
        in("ft-filter").queryParam("gift", "false").get("/api/doc/TestSheet").then().statusCode(200).body("$", hasSize(0));
    }

    private static ValidatableResponse found(String tenant, String doctype, String key, String value, String... names) {
        return in(tenant).queryParam(key, value).get("/api/doc/" + doctype).then().statusCode(200).body("name", containsInAnyOrder(names));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-find/admin")
    void aFilterFindsOldSpellingsOfItsValue() throws Exception {
        String now = sheet("ft-find", "\"gift\":true,\"boxes\":3").statusCode(201).extract().path("name");
        String old = sheet("ft-find", "\"note\":\"old\"").statusCode(201).extract().path("name");
        stored("ft-find", old, "{\"gift\":\"yes\",\"boxes\":3.0}");
        found("ft-find", "TestSheet", "gift", "yes", now, old);
        found("ft-find", "TestSheet", "gift", "true", now);
        found("ft-find", "TestSheet", "gift", "no");
        for (String value : List.of("3", "3.0")) found("ft-find", "TestSheet", "boxes", value, now, old);
        in("ft-find").queryParam("boxes", "3").queryParam("gift", "true").get("/api/doc/TestSheet").then().body("name", contains(now));   // the spellings of one filter do not loosen another
        stored("ft-find", old, "{\"gift\":1}");
        found("ft-find", "TestSheet", "gift", "1", now, old);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-range/admin")
    void aFractionMayBoundARangeOfWholeNumbers() {
        ExpressFixtures.tenant(store, "ft-range");
        String[] n = new String[5];
        for (int i : List.of(3, 4)) n[i] = in("ft-range").body("{\"customer\":\"C001\",\"pieces\":" + i + "}").post("/api/doc/TestParcel").then().statusCode(201).extract().path("name");
        String[] negative = {in("ft-range").body("{\"customer\":\"C001\",\"pieces\":-3}").post("/api/doc/TestParcel").then().statusCode(201).extract().path("name")};
        found("ft-range", "TestParcel", "pieces__gt", "3.5", n[4]);
        found("ft-range", "TestParcel", "pieces__gte", "3.5", n[4]);
        found("ft-range", "TestParcel", "pieces__lt", "3.5", n[3], negative[0]);
        found("ft-range", "TestParcel", "pieces__lte", "3.5", n[3], negative[0]);
        found("ft-range", "TestParcel", "pieces__lt", "-2.5", negative[0]);
        found("ft-range", "TestParcel", "pieces__lte", "-3.5");
        found("ft-range", "TestParcel", "pieces__gt", "3", n[4]);
        found("ft-range", "TestParcel", "pieces", "3.0", n[3]);
        in("ft-range").queryParam("pieces", "3.5").get("/api/doc/TestParcel").then().statusCode(422).body("details.code", contains("doctype.filter.wrong-type"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ft-tiny/admin")
    void aRangeFilterRefusesANumberTooSmallToRoundOut() {
        assertTimeoutPreemptively(SOON, () -> in("ft-tiny").queryParam("cod_amount__gt", "1e-60000000").get("/api/doc/CustomerOrder").then()
                .statusCode(422).body("details.code", contains("doctype.filter.wrong-type")));
    }
}
