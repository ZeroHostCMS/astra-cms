package io.astra.server;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.store.DocumentStore;
import io.astra.spi.doc.Document;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One document, one text per language: written with Content-Language, read with Accept-Language. */
@QuarkusTest
class TranslatableContentTest {

    @Inject DocumentStore store;
    @Inject AgroalDataSource dataSource;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private static String article(String tenant, String body) {
        return in(tenant).body(body).post("/api/doc/Article").then().statusCode(201).extract().path("name");
    }

    @Test
    @TestSecurity(user = "u-editor", roles = "/tenants/tc-a/editor")
    void eachReaderGetsTheirLanguageAndEachWriterChangesOnlyTheirs() {
        String url = "/api/doc/Article/" + article("tc-a", "{\"title\":\"Opening hours\",\"body\":\"We open at 8.\"}");
        in("tc-a").header("Content-Language", "vi-VN").body("{\"title\":\"Giờ mở cửa\",\"status\":\"Published\"}").put(url).then().statusCode(200);

        in("tc-a").header("Accept-Language", "vi").get(url).then().statusCode(200).header("Content-Language", "vi")
                .body("data.title", equalTo("Giờ mở cửa")).body("data.body", equalTo("We open at 8."))   // not translated yet
                .body("data.status", equalTo("Published")).body("data", not(hasKey("_i18n"))).body("$", not(hasKey("translations")));
        in("tc-a").get(url).then().header("Content-Language", "en").body("data.title", equalTo("Opening hours"));
        in("tc-a").header("Accept-Language", "vi").get("/api/doc/Article").then().body("[0].data.title", equalTo("Giờ mở cửa"));
        in("tc-a").queryParam("locale", "all").get(url).then().body("data.title", equalTo("Opening hours"))
                .body("translations.en.title", equalTo("Opening hours")).body("translations.vi", equalTo(Map.of("title", "Giờ mở cửa")));

        in("tc-a").body("{\"title\":\"Hours\"}").put(url).then().statusCode(200);
        in("tc-a").header("Accept-Language", "vi").get(url).then().body("data.title", equalTo("Giờ mở cửa"));
        in("tc-a").header("Content-Language", "vi").body("{\"title\":\"\"}").put(url).then().statusCode(200);
        in("tc-a").header("Accept-Language", "vi").get(url).then().body("data.title", equalTo("Hours"));
    }

    @Test
    @TestSecurity(user = "u-editor", roles = "/tenants/tc-b/editor")
    void aDocumentFirstWrittenInAnotherLanguageHasADefaultText() {
        String name = in("tc-b").header("Content-Language", "vi").body("{\"title\":\"Tin mới\"}").post("/api/doc/Article")
                .then().statusCode(201).extract().path("name");
        in("tc-b").get("/api/doc/Article/" + name).then().body("data.title", equalTo("Tin mới"));
        in("tc-b").body("{\"title\":\"News\"}").put("/api/doc/Article/" + name).then().statusCode(200);
        in("tc-b").header("Accept-Language", "vi").get("/api/doc/Article/" + name).then().body("data.title", equalTo("Tin mới"));
        in("tc-b").get("/api/doc/Article/" + name).then().body("data.title", equalTo("News"));
        TenantContext.run("tc-b", () -> {
            Document d = store.get("Article", name).orElseThrow();
            assertEquals("News", d.getString("title"));
            assertEquals(Optional.of("Tin mới"), d.translation(Locale.forLanguageTag("vi-VN"), "title"));
            assertEquals(Optional.empty(), d.translation(Locale.JAPANESE, "title"));
        });
    }

    @Test
    @TestSecurity(user = "u-editor", roles = "/tenants/tc-c/editor")
    void severalLanguagesCanBeWrittenAtOnce() {
        String name = article("tc-c", "{\"translations\":{\"en\":{\"title\":\"Rates\"},\"vi\":{\"title\":\"Bảng giá\"}}}");
        in("tc-c").get("/api/doc/Article/" + name).then().body("data.title", equalTo("Rates"));
        in("tc-c").header("Accept-Language", "vi").get("/api/doc/Article/" + name).then().body("data.title", equalTo("Bảng giá"));
    }

    @Test
    @TestSecurity(user = "u-editor", roles = "/tenants/tc-d/editor")
    void whatCannotBeTranslatedIsRefused() {
        in("tc-d").body("{\"title\":\"x\",\"_i18n\":{\"vi\":{\"title\":\"y\"}}}").post("/api/doc/Article").then().statusCode(422)
                .body("details[0].code", equalTo("doctype.field.reserved"));
        in("tc-d").header("Content-Language", "fr").body("{\"title\":\"x\"}").post("/api/doc/Article").then().statusCode(422)
                .body("details[0].code", equalTo("doc.translation.language"));
        in("tc-d").body("{\"title\":\"x\",\"translations\":{\"fr\":{\"title\":\"y\"}}}").post("/api/doc/Article").then().statusCode(422)
                .body("details[0].code", equalTo("doc.translation.language"));
        in("tc-d").body("{\"title\":\"x\",\"translations\":{\"vi\":{\"status\":\"Published\"}}}").post("/api/doc/Article").then().statusCode(422)
                .body("details[0].code", equalTo("doc.translation.field"));
        in("tc-d").body("{\"title\":\"x\",\"translations\":{\"vi\":{\"title\":{\"a\":1}}}}").post("/api/doc/Article").then().statusCode(422)
                .body("details[0].code", equalTo("doc.translation.not-text"));
        in("tc-d").body("{\"translations\":{\"vi\":{\"title\":\" \"}}}").post("/api/doc/Article").then().statusCode(422)
                .body("details[0].code", equalTo("doctype.field.required"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/tc-e/admin")
    void theDefaultLanguageIsFixedOnceSomethingIsTranslated() {
        article("tc-e", "{\"title\":\"A\",\"translations\":{\"vi\":{\"title\":\"B\"}}}");
        in("tc-e").body("{\"default_locale\":\"vi\"}").post("/api/doc/TenantSettings").then().statusCode(422)
                .body("details[0].code", equalTo("tenant.locale.in-use"));
        in("tc-e").body("{\"default_locale\":\"en\"}").post("/api/doc/TenantSettings").then().statusCode(201);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/tc-f/admin")
    void translationsFollowAnAmendmentAndASubmittedDocumentStaysClosed() {
        String name = in("tc-f").body("{\"headline\":\"Closed\",\"translations\":{\"vi\":{\"headline\":\"Đóng cửa\"}}}").post("/api/doc/TestNotice")
                .then().statusCode(201).extract().path("name");
        String url = "/api/doc/TestNotice/" + name;
        in("tc-f").post(url + "/submit").then().statusCode(200);
        in("tc-f").header("Content-Language", "vi").body("{\"headline\":\"x\"}").put(url).then().statusCode(422)
                .body("details[0].code", equalTo("doc.submitted-immutable"));
        in("tc-f").post(url + "/cancel").then().statusCode(200);
        in("tc-f").header("Accept-Language", "vi").post(url + "/amend").then().statusCode(201).body("data.headline", equalTo("Đóng cửa"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/tc-g/admin")
    void filtersReadTheDefaultLanguageThroughTheirIndex() throws Exception {
        in("tc-g").body("{\"headline\":\"Sale\",\"translations\":{\"vi\":{\"headline\":\"Giảm giá\"}}}").post("/api/doc/TestNotice").then().statusCode(201);
        in("tc-g").header("Accept-Language", "vi").queryParam("headline", "Sale").get("/api/doc/TestNotice").then()
                .body("size()", equalTo(1)).body("[0].data.headline", equalTo("Giảm giá"));
        in("tc-g").header("Accept-Language", "vi").queryParam("headline", "Giảm giá").get("/api/doc/TestNotice").then().body("size()", equalTo(0));
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            StringBuilder plan = new StringBuilder();
            try (Statement st = c.createStatement()) {
                st.execute("SELECT set_config('astra.tenant', 'tc-g', true)");
                st.execute("SET LOCAL enable_seqscan = off");
                try (ResultSet rs = st.executeQuery("EXPLAIN SELECT * FROM astra_doc WHERE doctype = 'TestNotice' AND astra_ext.astra_field(data, 'headline') = 'Sale'")) {
                    while (rs.next()) plan.append(rs.getString(1)).append('\n');
                }
            }
            c.rollback();
            assertTrue(plan.toString().contains("Index Cond") && plan.toString().contains("astra_field(data, 'headline'"), plan.toString());
        }
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/tc-h/admin")
    void personalDataIsMaskedForAgentsInEveryLanguage() {
        String name = in("tc-h").body("{\"headline\":\"H\",\"contact\":\"Jane Doe\",\"translations\":{\"vi\":{\"contact\":\"Nguyễn Văn A\"}}}")
                .post("/api/doc/TestNotice").then().statusCode(201).extract().path("name");
        for (String language : List.of("en", "vi")) {
            String text = in("tc-h").header("Accept", "application/json, text/event-stream").header("Accept-Language", language)
                    .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"get_document\",\"arguments\":"
                            + "{\"doctype\":\"TestNotice\",\"name\":\"" + name + "\"}}}")
                    .post("/mcp").then().statusCode(200).body("result.isError", equalTo(false))
                    .body("result.structuredContent.data.contact", containsString("***")).extract().asString();
            assertTrue(!text.contains("Jane") && !text.contains("Nguyễn") && !text.contains("_i18n"), text);
        }
    }
}
