package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.endsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The tenant's zone decides the business date; the caller's only how a date-time is written in the answer. */
@QuarkusTest
class TimeZoneTest {

    private static final String ORDER = "{\"customer\":\"C001\",\"receiver_name\":\"A\",\"receiver_phone\":\"0901234567\",\"receiver_address\":\"x\","
            + "\"weight_kg\":1}";

    @Inject DocumentStore store;
    @Inject BusinessClock clock;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private void tenant(String tenant, String zone) {
        ExpressFixtures.tenant(store, tenant);
        TenantContext.run(tenant, () -> store.insert("TenantSettings", Map.of("time_zone", zone), "fixture"));
    }

    private static String submitted(String tenant) {
        String name = in(tenant).body(ORDER).post("/api/doc/CustomerOrder").then().statusCode(201).extract().path("name");
        in(tenant).post("/api/doc/CustomerOrder/" + name + "/submit").then().statusCode(200);
        return name;
    }

    private static List<String> postingDates(String tenant, String voucher) {
        return in(tenant).queryParam("voucher_no", voucher).get("/api/ledger/entries").then().statusCode(200).extract().path("posting_date");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = {"/tenants/tz-hcm/admin", "/tenants/tz-ny/admin"})
    void twoTenantsAreOnTheirOwnDayAtTheSameMoment() {
        tenant("tz-hcm", "Asia/Ho_Chi_Minh");
        tenant("tz-ny", "America/New_York");
        QuarkusMock.installMockForType(Clock.fixed(Instant.parse("2026-12-31T18:30:00Z"), ZoneOffset.UTC), Clock.class);

        String hcm = submitted("tz-hcm");
        String ny = submitted("tz-ny");
        assertTrue(hcm.startsWith("ORD-20270101-"), hcm);
        assertTrue(ny.startsWith("ORD-20261231-"), ny);
        assertEquals(List.of("2027-01-01", "2027-01-01"), postingDates("tz-hcm", hcm));
        assertEquals(List.of("2026-12-31", "2026-12-31"), postingDates("tz-ny", ny));

        QuarkusMock.installMockForType(Clock.fixed(Instant.parse("2027-01-31T17:00:00Z"), ZoneOffset.UTC), Clock.class);
        in("tz-hcm").post("/api/doc/CustomerOrder/" + hcm + "/cancel").then().statusCode(200);
        assertEquals("2027-02-01", postingDates("tz-hcm", hcm).getFirst(), "a reversal is dated the tenant's today");
    }

    @Test
    void daylightSavingIsTheZonesAndNotAFixedOffset() {
        tenant("tz-dst", "America/New_York");
        TenantContext.run("tz-dst", () -> {
            assertEquals(LocalDate.of(2026, 1, 14), clock.dateOf(Instant.parse("2026-01-15T04:30:00Z")));   // UTC−5
            assertEquals(LocalDate.of(2026, 7, 15), clock.dateOf(Instant.parse("2026-07-15T04:30:00Z")));   // UTC−4
        });
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/tz-dt/admin")
    void dateTimesAreStoredWithAnOffsetAndShownInTheCallersZone() {
        tenant("tz-dt", "Asia/Ho_Chi_Minh");
        String url = "/api/doc/TestNotice/" + in("tz-dt").body("{\"headline\":\"x\",\"starts_at\":\"2026-12-23T09:00\"}").post("/api/doc/TestNotice")
                .then().statusCode(201).body("data.starts_at", equalTo("2026-12-23T09:00:00+07:00")).extract().path("name");
        String created = in("tz-dt").get(url).then().body("data.starts_at", equalTo("2026-12-23T09:00:00+07:00")).extract().path("createdAt");
        String tokyo = in("tz-dt").header("X-Astra-Timezone", "Asia/Tokyo").get(url).then()
                .body("data.starts_at", equalTo("2026-12-23T11:00:00+09:00")).extract().path("createdAt");
        assertTrue(created.endsWith("Z") && tokyo.endsWith("+09:00"), created + " / " + tokyo);
        assertEquals(Instant.parse(created), OffsetDateTime.parse(tokyo).toInstant());

        in("tz-dt").queryParam("starts_at", "2026-12-23T09:00").get("/api/doc/TestNotice").then().body("size()", equalTo(1));
        in("tz-dt").body("{\"starts_at\":\"tomorrow\"}").put(url).then().statusCode(422).body("details[0].code", equalTo("doctype.field.not-a-datetime"));
        in("tz-dt").body("{\"starts_at\":\"2026-12-23T02:00:00Z\"}").put(url).then().statusCode(200).body("data.starts_at", equalTo("2026-12-23T02:00:00Z"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/tz-gl/admin")
    void ledgerMomentsFollowTheCallerAndLedgerDatesDoNot() {
        tenant("tz-gl", "Asia/Ho_Chi_Minh");
        String order = submitted("tz-gl");
        List<String> dates = postingDates("tz-gl", order);
        in("tz-gl").header("X-Astra-Timezone", "Asia/Tokyo").queryParam("voucher_no", order).get("/api/ledger/entries").then()
                .body("posting_date", equalTo(dates)).body("posted_at", everyItem(endsWith("+09:00")));
    }

    @Test
    void noCodeAsksTheServerWhatDayItIs() throws IOException {
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of(".."))) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).filter(f -> f.toString().contains("/src/main/java/"))
                    .filter(f -> !f.toString().contains("/.claude/")).toList()) {
                String code = Files.readString(p);
                if (code.contains("LocalDate.now()") || code.contains("LocalDateTime.now()") || code.contains("ZoneId.systemDefault()")) found.add(p.toString());
            }
        }
        assertEquals(List.of(), found);
    }
}
