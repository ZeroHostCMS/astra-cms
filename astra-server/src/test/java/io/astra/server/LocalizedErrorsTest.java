package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One error, any language: the sentence follows Accept-Language, the code and parameters never change. */
@QuarkusTest
class LocalizedErrorsTest {

    @Inject DocumentStore store;

    private static RequestSpecification in(String tenant, String language) {
        RequestSpecification r = given().header("X-Astra-Tenant", tenant).contentType("application/json");
        return language == null ? r : r.header("Accept-Language", language);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/le-a/admin")
    void aRejectedDocumentSaysWhyInTheCallersLanguage() {
        ExpressFixtures.tenant(store, "le-a");
        String missing = "{\"customer\":\"C001\"}";
        JsonPath en = in("le-a", null).body(missing).post("/api/doc/CustomerOrder").then().statusCode(422).extract().jsonPath();
        JsonPath vi = in("le-a", "vi").body(missing).post("/api/doc/CustomerOrder").then().statusCode(422)
                .header("Content-Language", "vi").extract().jsonPath();
        assertEquals("validation", en.getString("error"));
        assertEquals("validation", vi.getString("error"));
        assertTrue(en.getList("errors").contains("field 'receiver_name' is required"), en.getList("errors").toString());
        assertTrue(vi.getList("errors").contains("trường 'receiver_name' là bắt buộc"), vi.getList("errors").toString());
        assertEquals(en.getList("details.code"), vi.getList("details.code"));
        assertEquals(en.getList("details.field"), vi.getList("details.field"));
        assertTrue(en.getList("details.code").contains("doctype.field.required"));
        assertNotEquals(en.getList("details.message"), vi.getList("details.message"));
    }

    @Test
    @TestSecurity(user = "u-care", roles = "/tenants/le-b/care")
    void everyRefusalHasACode() {
        for (String language : new String[] {null, "vi"}) {
            in("le-b", language).get("/api/doc/CustomerOrder/NOPE").then().statusCode(404).body("code", equalTo("doc.not-found"));
            in("le-b", language).get("/api/doc/Nope").then().statusCode(404).body("code", equalTo("doctype.unknown"));
            in("le-b", language).body("{}").post("/api/doc/PricingRule").then().statusCode(403).body("code", equalTo("permission.create"));
            in("le-other", language).get("/api/doctype").then().statusCode(403).body("code", equalTo("tenant.not-a-member"));
        }
        assertNotEquals(in("le-b", "en").get("/api/doc/CustomerOrder/NOPE").jsonPath().getString("error"),
                in("le-b", "vi").get("/api/doc/CustomerOrder/NOPE").jsonPath().getString("error"));
    }

    /** The HTTP layer refuses it before any of Astra's code runs: a challenge with no body, in no language. */
    @Test
    void anUnauthenticatedCallerGetsABareChallenge() {
        assertEquals("", in("le-c", "vi").get("/api/doctype").then().statusCode(401).extract().asString());
    }

    @Test
    @TestSecurity(user = "u-two", roles = {"/tenants/le-d/admin", "/tenants/le-e/admin"})
    void anAmbiguousTenantIsABadRequestWithACode() {
        given().get("/api/doctype").then().statusCode(400).body("code", equalTo("tenant.unresolved"));
    }
}
