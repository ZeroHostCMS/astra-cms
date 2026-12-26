package io.astra.server;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.registry.DocTypeRegistry;
import io.astra.doctype.store.DocumentStore;
import io.astra.kernel.app.AppRegistry;
import io.astra.spi.app.AstraApp;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.PermissionRule;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.OidcSecurity;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code read: own}: a user sees the documents they own, and no sign that anybody else's exist. */
@QuarkusTest
@TestProfile(OwnReadPermissionTest.ErrandsBehindReplicaAndLedger.class)
class OwnReadPermissionTest {

    /** Puts a replica and both ledgers behind the DocType with own reads, so the endpoints that cannot filter by owner can be asked. */
    public static class ErrandsBehindReplicaAndLedger implements QuarkusTestProfile {
        @Override public Map<String, String> getConfigOverrides() {
            return Map.of("astra.cdc.replicas", "replica_waybill:TestErrand", "astra.ledger.account-doctype", "TestErrand",
                    "astra.stock.warehouse-doctype", "TestErrand");
        }
    }

    private static final String URL = "/api/doc/TestErrand";
    private static final String ME = "u-me";
    private static final String OTHER = "u-other";

    @Inject DocumentStore store;
    @Inject AgroalDataSource dataSource;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    /** A draft created through the kernel, which checks no read permission. */
    private String errand(String tenant, String owner, String area) {
        return TenantContext.call(tenant, () -> store.insert("TestErrand", Map.of("title", "x", "area", area), owner)).name();
    }

    private String errand(String tenant, String owner, int docstatus) {
        String name = errand(tenant, owner, "north");
        TenantContext.run(tenant, () -> {
            if (docstatus > 0) store.submit("TestErrand", name).orElseThrow();
            if (docstatus > 1) store.cancel("TestErrand", name).orElseThrow();
        });
        return name;
    }

    private static ValidatableResponse mcp(String tenant, String tool, String arguments) {
        return in(tenant).header("Accept", "application/json, text/event-stream")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}")
                .post("/mcp").then().statusCode(200);
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/own-a/clerk")
    void aListHoldsOnlyTheCallersDocumentsWhateverTheFilter() {
        String north = errand("own-a", ME, "north");
        String south = errand("own-a", ME, "south");
        String submitted = errand("own-a", ME, 1);
        errand("own-a", OTHER, "north");
        errand("own-a", OTHER, 1);
        in("own-a").get(URL).then().statusCode(200).body("name", equalTo(List.of(submitted, south, north)));
        in("own-a").queryParam("area", "north").get(URL).then().body("name", equalTo(List.of(submitted, north)));
        in("own-a").queryParam("area", "north").queryParam("docstatus", "0").get(URL).then().body("name", equalTo(List.of(north)));
        in("own-a").queryParam("created_at__gt", "2020-01-01").get(URL).then().body("name", equalTo(List.of(submitted, south, north)));
        in("own-a").queryParam("owner", OTHER).get(URL).then().statusCode(422).body("details[0].code", equalTo("doctype.filter.unknown"));
        in("own-a").queryParam("onlyOwner", "").get(URL).then().statusCode(422);
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/own-b/clerk")
    void pagesAreFullAndEndWhereTheCallersDocumentsEnd() {
        List<String> mine = new ArrayList<>();
        errand("own-b", OTHER, "north");
        for (int i = 0; i < 6; i++) {
            mine.addFirst(errand("own-b", ME, "north"));
            errand("own-b", OTHER, "north");
            errand("own-b", OTHER, "north");
        }
        Response first = in("own-b").queryParam("limit", 3).get(URL);
        assertEquals(mine.subList(0, 3), first.path("name"));
        String cursor = first.header("X-Next-Cursor");
        Response second = in("own-b").queryParam("limit", 3).queryParam("after", cursor).get(URL);
        assertEquals(mine.subList(3, 6), second.path("name"));
        assertNull(second.header("X-Next-Cursor"));   // an older document of somebody else is not a next page
        in("own-b").queryParam("limit", 2).queryParam("offset", 3).get(URL).then().body("name", equalTo(mine.subList(3, 5)));
        in("own-b").queryParam("limit", 2).queryParam("offset", 6).get(URL).then().body("size()", equalTo(0));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/own-c/clerk")
    void anotherPersonsDocumentAnswersLikeANameThatDoesNotExist() {
        String missing = "ERR-99999";
        for (int docstatus : List.of(0, 1, 2)) {
            String theirs = errand("own-c", OTHER, docstatus);
            sameAnswer(in("own-c").get(URL + "/" + theirs), theirs, in("own-c").get(URL + "/" + missing), missing);
            sameAnswer(in("own-c").queryParam("locale", "all").get(URL + "/" + theirs), theirs, in("own-c").queryParam("locale", "all").get(URL + "/" + missing), missing);
            for (String patch : List.of("{\"title\":\"mine now\"}", "{\"nothing\":1}")) {
                sameAnswer(in("own-c").body(patch).put(URL + "/" + theirs), theirs, in("own-c").body(patch).put(URL + "/" + missing), missing);
                sameAnswer(in("own-c").header("If-Match", "77").body(patch).put(URL + "/" + theirs), theirs,
                        in("own-c").header("If-Match", "77").body(patch).put(URL + "/" + missing), missing);
            }
            for (String action : List.of("submit", "cancel", "amend")) {
                sameAnswer(in("own-c").post(URL + "/" + theirs + "/" + action), theirs, in("own-c").post(URL + "/" + missing + "/" + action), missing);
            }
            Document after = TenantContext.call("own-c", () -> store.get("TestErrand", theirs)).orElseThrow();
            assertEquals(docstatus, after.docstatus());
            assertEquals("x", after.get("title"));
        }
    }

    private static void sameAnswer(Response theirs, String name, Response missing, String missingName) {
        assertEquals(404, theirs.statusCode());
        assertEquals(404, missing.statusCode());
        assertEquals(missing.asString().replace(missingName, name), theirs.asString());
        assertEquals(missing.headers().asList().stream().map(h -> h.getName()).toList(), theirs.headers().asList().stream().map(h -> h.getName()).toList());
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/own-d/clerk")
    void theOwnerWorksWithTheirDocumentAsUsual() {
        String name = in("own-d").body("{\"title\":\"x\"}").post(URL).then().statusCode(201).body("owner", equalTo(ME)).extract().path("name");
        in("own-d").get(URL + "/" + name).then().statusCode(200);
        in("own-d").body("{\"title\":\"y\"}").put(URL + "/" + name).then().statusCode(200).body("data.title", equalTo("y"));
        in("own-d").post(URL + "/" + name + "/amend").then().statusCode(422);
        in("own-d").post(URL + "/" + name + "/submit").then().statusCode(200);
        in("own-d").post(URL + "/" + name + "/cancel").then().statusCode(200);
        in("own-d").post(URL + "/" + name + "/amend").then().statusCode(201).body("name", equalTo(name + "-1")).body("owner", equalTo(ME));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/own-m/clerk")
    void anAmendmentBySomebodyElseIsMentionedWithoutItsName() {
        String mine = errand("own-m", ME, 2);
        String theirs = TenantContext.call("own-m", () -> store.amend("TestErrand", mine, OTHER)).orElseThrow().name();
        String body = in("own-m").post(URL + "/" + mine + "/amend").then().statusCode(422)
                .body("details[0].code", equalTo("doc.amend.already-done")).extract().asString();
        assertFalse(body.contains(theirs));
        String again = errand("own-m", ME, 2);
        String own = in("own-m").post(URL + "/" + again + "/amend").then().statusCode(201).extract().path("name");
        in("own-m").post(URL + "/" + again + "/amend").then().statusCode(422).body("details[0].code", equalTo("doc.amend.already"))
                .body("errors[0]", equalTo(again + " was already amended as " + own));
    }

    @Test
    void ownReadsHaveAnIndexByOwner() throws Exception {
        try (var conn = dataSource.getConnection(); var rs = conn.createStatement().executeQuery(
                "SELECT i.indisvalid, pg_get_indexdef(i.indexrelid) FROM pg_index i WHERE i.indexrelid = to_regclass('astra_doc_owner_idx')")) {
            assertTrue(rs.next() && rs.getBoolean(1));
            assertTrue(rs.getString(2).endsWith("(tenant_id, doctype, owner, modified_at DESC, name DESC)"));
        }
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/own-e/courier")
    void aReaderWithoutWritesIsRefusedOnTheirOwnAndFindsNothingElse() {
        String mine = errand("own-e", ME, "north");
        String theirs = errand("own-e", OTHER, "north");
        in("own-e").body("{\"title\":\"y\"}").put(URL + "/" + mine).then().statusCode(403);
        in("own-e").body("{\"title\":\"y\"}").put(URL + "/" + theirs).then().statusCode(404);
        in("own-e").post(URL + "/" + mine + "/submit").then().statusCode(403);
        in("own-e").post(URL + "/" + theirs + "/submit").then().statusCode(404);
    }

    @Test
    @TestSecurity(user = ME, roles = {"/tenants/own-f/clerk", "/tenants/own-f/auditor"})
    void anyFullReadRuleWinsOverOwn() {
        String mine = errand("own-f", ME, "north");
        String theirs = errand("own-f", OTHER, "north");
        in("own-f").get(URL).then().body("name", equalTo(List.of(theirs, mine)));
        in("own-f").get(URL + "/" + theirs).then().statusCode(200);
        in("own-f").body("{\"title\":\"y\"}").put(URL + "/" + theirs).then().statusCode(200);
        mcp("own-f", "search_documents", "{\"doctype\":\"TestErrand\"}").body("result.structuredContent.items.name", hasItems(mine, theirs));
        mcp("own-f", "test_errands", "{}").body("result.isError", equalTo(false));
        mcp("own-f", "ledger_trial_balance", "{}").body("result.isError", equalTo(false));
        for (String url : List.of("/api/replica/replica_waybill", "/api/ledger/trial-balance", "/api/ledger/entries", "/api/ledger/partitions",
                "/api/stock/balances", "/api/stock/entries")) {
            in("own-f").get(url).then().statusCode(200);
        }
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/own-g/robot")
    void withoutAReadRuleNothingChanges() {
        in("own-g").get(URL).then().statusCode(403).body("code", equalTo("permission.read"));
        in("own-g").get(URL + "/" + errand("own-g", ME, "north")).then().statusCode(403);
        mcp("own-g", "list_doctypes", "{}").body("result.structuredContent.items.name", not(hasItem("TestErrand")));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/own-h/clerk")
    void agentsFindOnlyTheCallersDocuments() {
        String mine = errand("own-h", ME, "north");
        String theirs = errand("own-h", OTHER, "north");
        mcp("own-h", "list_doctypes", "{}").body("result.structuredContent.items.name", hasItem("TestErrand"));
        mcp("own-h", "search_documents", "{\"doctype\":\"TestErrand\"}").body("result.structuredContent.items.name", equalTo(List.of(mine)));
        mcp("own-h", "search_documents", "{\"doctype\":\"TestErrand\",\"filters\":{\"area\":\"north\"},\"limit\":1}")
                .body("result.structuredContent.items.name", equalTo(List.of(mine)));
        mcp("own-h", "search_documents", "{\"doctype\":\"TestErrand\",\"filters\":{\"owner\":\"" + OTHER + "\"}}").body("result.isError", equalTo(true));
        mcp("own-h", "get_document", "{\"doctype\":\"TestErrand\",\"name\":\"" + mine + "\"}").body("result.structuredContent.name", equalTo(mine));
        String refused = mcp("own-h", "get_document", "{\"doctype\":\"TestErrand\",\"name\":\"" + theirs + "\"}").body("result.isError", equalTo(true)).extract().asString();
        String missing = mcp("own-h", "get_document", "{\"doctype\":\"TestErrand\",\"name\":\"ERR-99999\"}").body("result.isError", equalTo(true)).extract().asString();
        assertEquals(missing.replace("ERR-99999", theirs), refused);
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/own-i/clerk")
    void whatCannotBeFilteredByOwnerNeedsFullRead() {
        for (String url : List.of("/api/replica/replica_waybill", "/api/ledger/trial-balance", "/api/ledger/entries", "/api/ledger/partitions",
                "/api/stock/balances", "/api/stock/entries")) {
            in("own-i").get(url).then().statusCode(403).body("code", equalTo("permission.read"));
        }
        for (String tool : List.of("test_errands", "ledger_trial_balance")) {
            mcp("own-i", tool, "{}").body("result.isError", equalTo(true)).body("result.structuredContent.code", equalTo("permission.read"));
        }
    }

    @Test
    @TestSecurity(user = ME, roles = {"/tenants/own-j/clerk", "/tenants/own-k/auditor", "/tenants/own-l/robot"})
    @OidcSecurity(claims = @Claim(key = "preferred_username", value = "me"))
    void clientsLearnHowFarReadsReach() {
        ValidatableResponse me = given().get("/api/iam/me").then().statusCode(200);
        String errand = "tenants.find { it.tenant == '%s' }.permissions.TestErrand.%s";
        me.body(errand.formatted("own-j", "read"), equalTo(true)).body(errand.formatted("own-j", "readScope"), equalTo("own"))
                .body(errand.formatted("own-k", "read"), equalTo(true)).body(errand.formatted("own-k", "readScope"), equalTo("all"))
                .body(errand.formatted("own-l", "read"), equalTo(false)).body(errand.formatted("own-l", "readScope"), equalTo("none"));
    }

    @Test
    void aRuleReadsAllOwnOrNothingAndAnythingElseStopsTheStart() {
        assertTrue(rule("read: true").read());
        assertFalse(rule("read: true").readOwn());
        assertTrue(rule("read: yes").read());      // the word yes without quotes is a YAML boolean
        assertFalse(rule("read: own").read());     // code that knows only full reads must not take own for one
        assertTrue(rule("read: own").readOwn());
        assertFalse(rule("read: tools").read());   // nor reads by tools
        assertFalse(rule("read: tools").readOwn());
        assertTrue(rule("read: tools").readByTools());
        for (String none : List.of("read: false", "write: true")) {
            assertFalse(rule(none).readByTools());
            assertFalse(rule(none).read());
            assertFalse(rule(none).readOwn());
        }
        for (String wrong : List.of("mine", "Own", "\"yes\"", "\"true\"", "1", "[own]", "")) {
            InvalidArgumentException e = assertThrows(InvalidArgumentException.class, () -> rule("read: " + wrong), wrong);
            assertEquals("doctype.permission.read-invalid", Message.of(e).code());
        }
        assertFalse(new PermissionRule("clerk", false, true, true, false, true, true).readOwn());
    }

    /** Loads a DocType with one permission rule the way the server does when it starts. */
    private static PermissionRule rule(String attribute) {
        String yaml = "name: Probe\nkind: master\nfields: [ { name: title, type: Data } ]\npermissions:\n  - role: clerk\n    " + attribute + "\n";
        ClassLoader files = new ClassLoader(AstraApp.class.getClassLoader()) {
            @Override public InputStream getResourceAsStream(String name) {
                return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
            }
        };
        AstraApp app = (AstraApp) Proxy.newProxyInstance(files, new Class<?>[] {AstraApp.class},
                (proxy, method, args) -> method.getName().equals("doctypeResources") ? List.of("probe.doctype.yaml") : "probe");
        @SuppressWarnings("unchecked")
        Instance<AstraApp> installed = (Instance<AstraApp>) Proxy.newProxyInstance(Instance.class.getClassLoader(), new Class<?>[] {Instance.class},
                (proxy, method, args) -> Stream.of(app));
        return new DocTypeRegistry(new AppRegistry(installed)).require("Probe").permissions().getFirst();
    }
}
