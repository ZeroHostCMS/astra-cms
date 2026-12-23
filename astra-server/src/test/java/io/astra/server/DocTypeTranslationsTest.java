package io.astra.server;

import io.astra.doctype.registry.DocTypeRegistry;
import io.astra.doctype.store.DocumentStore;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Labels follow the reader's language; stored values and everything else about a DocType do not. */
@QuarkusTest
class DocTypeTranslationsTest {

    private static final Locale VI = Locale.forLanguageTag("vi");
    private static final String ORDER = "{\"customer\":\"C001\",\"receiver_name\":\"A\",\"receiver_phone\":\"0901234567\",\"receiver_address\":\"x\","
            + "\"zone\":\"Domestic\",\"service\":\"Express\",\"weight_kg\":1}";

    @Inject DocumentStore store;
    @Inject DocTypeRegistry registry;

    private static RequestSpecification in(String tenant, String language) {
        RequestSpecification r = given().header("X-Astra-Tenant", tenant).contentType("application/json");
        return language == null ? r : r.header("Accept-Language", language);
    }

    private static int overlay(String tenant, String yaml) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/yaml").body(yaml.getBytes(StandardCharsets.UTF_8))
                .put("/api/overlay/CustomerOrder").statusCode();
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/dt-a/admin")
    void labelsAreInTheCallersLanguageAndOptionsStayValues() {
        JsonPath en = in("dt-a", null).get("/api/doctype/CustomerOrder").then().statusCode(200)
                .body("name", equalTo("CustomerOrder")).body("label", equalTo("CustomerOrder")).body("$", not(hasKey("translations"))).extract().jsonPath();
        JsonPath vi = in("dt-a", "vi").get("/api/doctype/CustomerOrder").then().statusCode(200).body("label", equalTo("Đơn hàng")).extract().jsonPath();
        String service = "fields.find { it.name == 'service' }";
        assertEquals("COD amount", en.getString("fields.find { it.name == 'cod_amount' }.label"));
        assertEquals("Tiền thu hộ (COD)", vi.getString("fields.find { it.name == 'cod_amount' }.label"));
        assertEquals(List.of("Standard", "Express"), vi.getList(service + ".options"));
        assertEquals(Map.of("Standard", "Tiêu chuẩn", "Express", "Hỏa tốc"), vi.getMap(service + ".optionLabels"));
        assertEquals(Map.of("Standard", "Standard", "Express", "Express"), en.getMap(service + ".optionLabels"));
        in("dt-a", null).queryParam("translations", "all").get("/api/doctype/CustomerOrder").then().statusCode(200)
                .body("translations.vi.fields.service.options.Express", equalTo("Hỏa tốc"));
    }

    @Test
    void everyShippedDocTypeIsFullyTranslated() {
        List<String> missing = new ArrayList<>();
        for (DocTypeDefinition def : registry.all()) {
            if (def.module().equals("test")) continue;
            DocTypeDefinition.Translation t = def.translations().get(VI);
            if (t == null || t.label() == null) {
                missing.add(def.name());
                continue;
            }
            def.fields().forEach(f -> {
                DocTypeDefinition.FieldTranslation ft = t.fields().get(f.name());
                if (ft == null || ft.label() == null) missing.add(def.name() + "." + f.name());
                else if (f.type() == FieldType.SELECT && !ft.options().keySet().containsAll(f.options())) missing.add(def.name() + "." + f.name() + " options");
            });
        }
        assertEquals(List.of(), missing);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/dt-hn/admin")
    void anOverlaysPlainLabelIsInTheTenantsDefaultLanguage() throws Exception {
        ExpressFixtures.tenant(store, "dt-hn");
        TenantContext.run("dt-hn", () -> store.insert("TenantSettings", Map.of("default_locale", "vi"), "fixture"));
        assertEquals(200, overlay("dt-hn", Files.readString(Path.of("../tenants/hanoi-express/overlays/customer-order.overlay.yaml"))));
        String note = "fields.find { it.name == 'note' }.label";
        in("dt-hn", null).get("/api/doctype/CustomerOrder").then().body(note, equalTo("Ghi chú giao hàng"));
        in("dt-hn", "vi").get("/api/doctype/CustomerOrder").then().body(note, equalTo("Ghi chú giao hàng"))
                .body("fields.find { it.name == 'tax_code' }.label", equalTo("Mã số thuế"))
                .body("fields.find { it.name == 'cod_amount' }.label", equalTo("Tiền thu hộ (COD)"));
        in("dt-hn", "en").get("/api/doctype/CustomerOrder").then().body(note, equalTo("note"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = {"/tenants/dt-b/admin", "/tenants/dt-c/admin"})
    void anOverlayTranslatesForItsTenantAndWinsOverTheApp() {
        assertEquals(200, overlay("dt-b", """
                fields:
                  add: [ { name: gate, type: Select, options: [North, South], label: Gate } ]
                translations:
                  vi:
                    label: Đơn giao
                    fields:
                      gate: { label: Cổng, options: { North: Bắc } }
                      service: { options: { Express: Siêu tốc } }
                """));
        in("dt-b", "vi").get("/api/doctype/CustomerOrder").then().statusCode(200).body("label", equalTo("Đơn giao"))
                .body("fields.find { it.name == 'gate' }.optionLabels", equalTo(Map.of("North", "Bắc", "South", "South")))
                .body("fields.find { it.name == 'service' }.label", equalTo("Dịch vụ"))
                .body("fields.find { it.name == 'service' }.optionLabels", equalTo(Map.of("Standard", "Tiêu chuẩn", "Express", "Siêu tốc")));
        in("dt-c", "vi").get("/api/doctype/CustomerOrder").then().body("label", equalTo("Đơn hàng"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/dt-d/admin")
    void translationsOfThingsThatDoNotExistAreRefused() {
        given().header("X-Astra-Tenant", "dt-d").contentType("application/yaml").body("translations: { vi: { fields: { nope: X } } }".getBytes(StandardCharsets.UTF_8))
                .put("/api/overlay/CustomerOrder").then().statusCode(422).body("details.code", contains("doctype.translation.field-unknown"));
        given().header("X-Astra-Tenant", "dt-d").contentType("application/yaml")
                .body("translations: { vi: { fields: { zone: { options: { Moon: X } } } } }".getBytes(StandardCharsets.UTF_8))
                .put("/api/overlay/CustomerOrder").then().statusCode(422).body("details.code", contains("doctype.translation.option-unknown"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/dt-e/admin")
    void documentsStoreTheOptionNotItsLabel() {
        ExpressFixtures.tenant(store, "dt-e");
        in("dt-e", "vi").body(ORDER).post("/api/doc/CustomerOrder").then().statusCode(201).body("data.service", equalTo("Express"));
        in("dt-e", "vi").body(ORDER.replace("\"Express\"", "\"Hỏa tốc\"")).post("/api/doc/CustomerOrder").then().statusCode(422)
                .body("details[0].code", equalTo("doctype.field.not-an-option"));
    }
}
