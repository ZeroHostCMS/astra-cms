package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.tenant.TenantProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** One settings document per tenant: its languages, the zone of its business dates and the currency of its books. */
@QuarkusTest
class TenantSettingsTest {

    @Inject DocumentStore store;
    @Inject TenantProfile profile;
    @Inject GeneralLedger ledger;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    @Test
    void aTenantWithoutSettingsFollowsThePlatformDefaults() {
        TenantContext.run("ts-none", () -> {
            assertEquals(Locale.ENGLISH, profile.defaultLocale());
            assertEquals(List.of(Locale.ENGLISH, Locale.forLanguageTag("vi")), profile.locales());
            assertEquals(ZoneId.of("UTC"), profile.timeZone());
            assertEquals(Currency.getInstance("VND"), profile.baseCurrency());
        });
    }

    @Test
    @TestSecurity(user = "u-admin", roles = {"/tenants/ts-a/admin", "/tenants/ts-b/admin"})
    void settingsApplyAtOnceAndToTheirTenantOnly() {
        TenantContext.run("ts-a", () -> assertEquals(ZoneId.of("UTC"), profile.timeZone()));   // cached before the change
        in("ts-a").body("{\"default_locale\":\"vi\",\"locales\":[\"vi\",\"en\"],\"time_zone\":\"Asia/Ho_Chi_Minh\",\"base_currency\":\"USD\"}")
                .post("/api/doc/TenantSettings").then().statusCode(201).body("name", equalTo("settings"));
        TenantContext.run("ts-a", () -> {
            assertEquals(Locale.forLanguageTag("vi"), profile.defaultLocale());
            assertEquals(ZoneId.of("Asia/Ho_Chi_Minh"), profile.timeZone());
            assertEquals(Currency.getInstance("USD"), profile.baseCurrency());
        });
        TenantContext.run("ts-b", () -> assertEquals(ZoneId.of("UTC"), profile.timeZone()));
        in("ts-b").get("/api/doc/TenantSettings/settings").then().statusCode(404).body("code", equalTo("doc.not-found"));
        in("ts-a").body("{\"time_zone\":\"UTC\"}").post("/api/doc/TenantSettings").then().statusCode(422)
                .body("details[0].code", equalTo("doc.already-exists"));   // one per tenant
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ts-c/admin")
    void valuesTheJdkDoesNotKnowAreRefused() {
        in("ts-c").body("{\"default_locale\":\"not a tag\",\"time_zone\":\"Mars/Olympus\",\"base_currency\":\"ZZZ\"}")
                .post("/api/doc/TenantSettings").then().statusCode(422)
                .body("details.code", contains("tenant.locale.invalid", "tenant.timezone.invalid", "money.currency.unknown"))
                .body("details.field", contains("default_locale", "time_zone", "base_currency"));
        in("ts-c").body("{\"default_locale\":\"vi\",\"locales\":[\"en\"]}").post("/api/doc/TenantSettings").then().statusCode(422)
                .body("details.code", hasItem("tenant.locale.default-not-offered"));
    }

    @Test
    @TestSecurity(user = "u-sales", roles = "/tenants/ts-d/sales")
    void onlyTheTenantsAdminsChangeThem() {
        in("ts-d").body("{\"time_zone\":\"UTC\"}").post("/api/doc/TenantSettings").then().statusCode(403);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ts-e/admin")
    void theBaseCurrencyIsFixedOnceTheBooksHaveEntries() {
        ExpressFixtures.tenant(store, "ts-e");
        in("ts-e").body("{\"base_currency\":\"VND\",\"time_zone\":\"UTC\"}").post("/api/doc/TenantSettings").then().statusCode(201);
        TenantContext.run("ts-e", () -> ledger.post("Test", "TS-1", LocalDate.of(2026, 3, 1),
                List.of(GeneralLedger.Entry.debit("112", null, BigDecimal.valueOf(1000)), GeneralLedger.Entry.credit("511", null, BigDecimal.valueOf(1000))), "opening"));
        in("ts-e").body("{\"base_currency\":\"USD\"}").put("/api/doc/TenantSettings/settings").then().statusCode(422)
                .body("details[0].code", equalTo("tenant.currency.in-use"));
        in("ts-e").body("{\"time_zone\":\"Asia/Phnom_Penh\"}").put("/api/doc/TenantSettings/settings").then().statusCode(200);
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/ts-f/admin")
    void aRejectedChangeLeavesTheOldSettingsInForce() {
        in("ts-f").body(Map.of("time_zone", "Asia/Tokyo")).post("/api/doc/TenantSettings").then().statusCode(201);
        in("ts-f").body(Map.of("time_zone", "Nowhere/Land")).put("/api/doc/TenantSettings/settings").then().statusCode(422);
        TenantContext.run("ts-f", () -> assertEquals(ZoneId.of("Asia/Tokyo"), profile.timeZone()));
    }
}
