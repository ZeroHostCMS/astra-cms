package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Business rules of the apps refuse in the caller's language, and text an app stores is in the tenant's. */
@QuarkusTest
class AppMessagesTest {

    @Inject DocumentStore store;

    private static JsonPath refused(String tenant, String language, String doctype, String body) {
        return given().header("X-Astra-Tenant", tenant).header("Accept-Language", language).contentType("application/json").body(body)
                .post("/api/doc/" + doctype).then().statusCode(422).extract().jsonPath();
    }

    private static void inBoth(String tenant, String doctype, String body, String code, String english, String vietnamese) {
        JsonPath en = refused(tenant, "en", doctype, body);
        JsonPath vi = refused(tenant, "vi", doctype, body);
        assertEquals(code, en.getString("details[0].code"));
        assertEquals(code, vi.getString("details[0].code"));
        assertEquals(english, en.getString("errors[0]"));
        assertEquals(vietnamese, vi.getString("errors[0]"));
    }

    @Test
    @TestSecurity(user = "u-hr", roles = {"/tenants/am-hrm/admin", "/tenants/am-hrm/hr"})
    void payrollRules() {
        inBoth("am-hrm", "SalaryComponent", "{\"abbr\":\"bad abbr\",\"component_name\":\"X\",\"component_type\":\"Earning\",\"calculation\":\"Fixed\","
                        + "\"account\":\"642\"}",
                "hrm.component.abbr-invalid", "abbr must be upper-case letters, digits or '_', e.g. BHXH",
                "abbr phải gồm chữ in hoa, chữ số hoặc '_', ví dụ BHXH");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/am-stms/admin")
    void dispatchRules() {
        inBoth("am-stms", "Hub", "{\"code\":\"H1\",\"hub_name\":\"Hub\",\"latitude\":10.7,\"longitude\":106.7,\"open_from\":\"18:00\",\"open_to\":\"08:00\"}",
                "stms.hub.hours", "a hub must open before it closes", "giờ mở cửa của hub phải trước giờ đóng cửa");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/am-ledger/admin")
    void aLedgerRemarkIsWrittenInTheTenantsLanguageWhoeverPosts() {
        ExpressFixtures.tenant(store, "am-ledger");
        TenantContext.run("am-ledger", () -> store.insert("TenantSettings", Map.of("default_locale", "vi"), "fixture"));
        String order = given().header("X-Astra-Tenant", "am-ledger").header("Accept-Language", "en").contentType("application/json")
                .body("{\"customer\":\"C001\",\"receiver_name\":\"A\",\"receiver_phone\":\"0901234567\",\"receiver_address\":\"x\","
                        + "\"zone\":\"Domestic\",\"service\":\"Standard\",\"weight_kg\":1}")
                .post("/api/doc/CustomerOrder").then().statusCode(201).extract().path("name");
        given().header("X-Astra-Tenant", "am-ledger").header("Accept-Language", "en").contentType("application/json")
                .post("/api/doc/CustomerOrder/" + order + "/submit").then().statusCode(200);
        String remark = given().header("X-Astra-Tenant", "am-ledger").queryParam("voucher_no", order).get("/api/ledger/entries")
                .then().statusCode(200).extract().path("[0].remarks");
        assertTrue(remark.startsWith("Cước vận chuyển"), remark);
    }
}
