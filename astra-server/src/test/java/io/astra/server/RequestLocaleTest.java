package io.astra.server;

import io.astra.doctype.jobs.TenantJobRunner;
import io.astra.doctype.store.DocumentStore;
import io.astra.spi.i18n.RequestLocale;
import io.astra.spi.job.TenantJob;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.ValidatableResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Which language and display zone a request gets, and that they reach the code that serves it. */
@QuarkusTest
class RequestLocaleTest {

    @Inject DocumentStore store;
    @Inject TenantJobRunner jobs;

    private static ValidatableResponse get(String tenant, String language) {
        var request = given().header("X-Astra-Tenant", tenant);
        if (language != null) request.header("Accept-Language", language);
        return request.get("/api/doctype").then();
    }

    private void settings(String tenant, Map<String, Object> values) {
        TenantContext.run(tenant, () -> {
            if (store.get("TenantSettings", "settings").isEmpty()) store.insert("TenantSettings", values, "fixture");
        });
    }

    @Test
    @TestSecurity(user = "u-admin", roles = {"/tenants/rl-a/admin", "/tenants/rl-en/admin", "/tenants/rl-vi/admin"})
    void theLanguageIsTheBestTheTenantOffers() {
        settings("rl-en", Map.of("locales", java.util.List.of("en")));
        settings("rl-vi", Map.of("default_locale", "vi"));
        get("rl-a", "vi-VN,vi;q=0.9,en;q=0.5").statusCode(200).header("Content-Language", "vi")
                .header("Vary", containsString("Accept-Language")).header("Vary", containsString("X-Astra-Timezone"));
        get("rl-a", null).header("Content-Language", "en");
        get("rl-a", "en-GB").header("Content-Language", "en");
        get("rl-a", "fr").header("Content-Language", "en");
        get("rl-a", ";;garbage").statusCode(200).header("Content-Language", "en");
        get("rl-en", "vi").header("Content-Language", "en");
        get("rl-vi", "fr").header("Content-Language", "vi");
        get("rl-vi", null).header("Content-Language", "vi");
        get("rl-vi", "en").header("Content-Language", "en");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/rl-a/admin")
    void anUnknownDisplayZoneIsABadRequest() {
        given().header("X-Astra-Tenant", "rl-a").header("X-Astra-Timezone", "Mars/Olympus").header("Accept-Language", "vi")
                .get("/api/doctype").then().statusCode(400).body("code", equalTo("request.timezone.invalid"))
                .body("params.zone", equalTo("Mars/Olympus"));
        given().header("X-Astra-Tenant", "rl-a").header("X-Astra-Timezone", "Asia/Tokyo")
                .get("/api/doctype").then().statusCode(200);
    }

    @Test
    void aJobSpeaksItsTenantsLanguage() {
        settings("rl-job", Map.of("default_locale", "vi"));
        jobs.runFor("rl-job");
        jobs.runFor("rl-job-default");
        assertEquals(Locale.forLanguageTag("vi"), LocaleProbe.SEEN.get("rl-job"));
        assertEquals(Locale.ENGLISH, LocaleProbe.SEEN.get("rl-job-default"));
        assertNull(RequestLocale.current().orElse(null), "the language must not outlive the job");
    }

    /** Records the language bound while jobs run. */
    @ApplicationScoped
    public static class LocaleProbe implements TenantJob {
        static final Map<String, Locale> SEEN = new ConcurrentHashMap<>();

        @Override public String name() { return "locale-probe"; }

        @Override public void run() { SEEN.put(TenantContext.require(), RequestLocale.locale()); }
    }
}
