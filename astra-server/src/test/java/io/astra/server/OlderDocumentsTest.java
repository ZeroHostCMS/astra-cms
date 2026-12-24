package io.astra.server;

import io.agroal.api.AgroalDataSource;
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
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Documents saved before amounts had a currency and date-times an offset keep working: they are put into the database
 * the way an older version left them, behind the kernel's back.
 */
@QuarkusTest
class OlderDocumentsTest {

    @Inject DocumentStore store;
    @Inject GeneralLedger ledger;
    @Inject TenantProfile profile;
    @Inject AgroalDataSource dataSource;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    /** Changes stored data directly, as the tenant. */
    private void stored(String tenant, String change, String where) throws Exception {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SELECT set_config('astra.tenant', '" + tenant + "', true)");
            st.executeUpdate("UPDATE astra_doc SET data = " + change + " WHERE " + where);
            c.commit();
        }
    }

    private static String order(String extra) {
        return "{\"customer\":\"C001\",\"receiver_name\":\"A\",\"receiver_phone\":\"0901234567\",\"receiver_address\":\"x\",\"weight_kg\":1" + extra + "}";
    }

    @Test
    @TestSecurity(user = "u-lan", roles = "/tenants/old-pay/hr")
    void payrollRunsOnDocumentsThatNameNoCurrency() throws Exception {
        HrmFixtures.tenant(store, "old-pay");
        stored("old-pay", "data - 'currency'", "true");
        String run = in("old-pay").body("{\"start_date\":\"" + HrmFixtures.START + "\",\"end_date\":\"" + HrmFixtures.END + "\"}")
                .post("/api/doc/PayrollEntry").then().statusCode(201).extract().path("name");
        in("old-pay").get("/api/doc/SalarySlip?payroll_entry=" + run).then().body("$", hasSize(3)).body("data.currency", everyItem(equalTo("VND")));

        stored("old-pay", "data - 'currency'", "doctype IN ('PayrollEntry', 'SalarySlip')");   // a draft run from before, slips and all
        in("old-pay").body("{\"posting_date\":\"2026-10-01\"}").put("/api/doc/PayrollEntry/" + run).then().statusCode(200);
        in("old-pay").body("{\"currency\":\"USD\"}").put("/api/doc/PayrollEntry/" + run).then().statusCode(422)
                .body("details[0].code", equalTo("hrm.payroll.locked-by-slips"));
        in("old-pay").post("/api/doc/PayrollEntry/" + run + "/submit").then().statusCode(200).body("data.employee_count", equalTo(3));
    }

    @Test
    @TestSecurity(user = "u-lan", roles = "/tenants/mix-pay/hr")
    void aBatchConvertsComponentsAndASlipPaysInItsRunsCurrency() throws Exception {
        HrmFixtures.tenant(store, "mix-pay");
        TenantContext.run("mix-pay", () -> store.insert("ExchangeRate",
                Map.of("from_currency", "USD", "to_currency", "VND", "rate", 25400, "effective_date", "2020-01-01"), "fixture"));
        stored("mix-pay", "data || '{\"currency\": \"USD\", \"amount\": 20}'", "doctype = 'SalaryComponent' AND name = 'LUNCH'");
        String period = "\"start_date\":\"" + HrmFixtures.START + "\",\"end_date\":\"" + HrmFixtures.END + "\"";
        String run = in("mix-pay").body("{" + period + "}").post("/api/doc/PayrollEntry").then().statusCode(201).extract().path("name");
        in("mix-pay").get("/api/doc/SalarySlip?payroll_entry=" + run).then()
                .body("find { it.data.employee == 'NV001' }.data.earnings.find { it.component == 'LUNCH' }.amount", equalTo(508_000));

        String dollars = in("mix-pay").body("{" + period + ",\"currency\":\"USD\"}").post("/api/doc/PayrollEntry").then().statusCode(201).extract().path("name");
        in("mix-pay").get("/api/doc/SalarySlip?payroll_entry=" + dollars).then().body("$", hasSize(0));   // nobody is paid in dollars
        in("mix-pay").body("{\"employee\":\"NV001\",\"payroll_entry\":\"" + dollars + "\"," + period + "}").post("/api/doc/SalarySlip")
                .then().statusCode(422).body("details[0].code", equalTo("hrm.slip.currency-mismatch"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/old-cod/admin")
    void aSubmittedOrderWithAFractionOfADongIsStillDelivered() throws Exception {
        ExpressFixtures.tenant(store, "old-cod");
        String order = in("old-cod").body(order(",\"cod_amount\":150000")).post("/api/doc/CustomerOrder").then().statusCode(201).extract().path("name");
        String waybill = in("old-cod").post("/api/doc/CustomerOrder/" + order + "/submit").then().statusCode(200).extract().path("data.waybill");
        stored("old-cod", "(data - 'currency') || '{\"cod_amount\": 150000.5}'", "name = '" + order + "'");
        TenantContext.run("old-cod", () -> {
            for (Map<String, Object> scan : List.<Map<String, Object>>of(Map.of("ops_status", "Picked Up"),
                    Map.of("ops_status", "At Hub", "current_hub", "HCM"), Map.of("ops_status", "Out for Delivery"), Map.of("ops_status", "Delivered"))) {
                store.update("Waybill", waybill, scan);
            }
            assertEquals(0, new BigDecimal(150001).compareTo(ledger.balance("1388", null)));
        });
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/old-kg/admin")
    void anOrderWhoseWeightIsNoNumberCanStillBeSubmitted() throws Exception {
        ExpressFixtures.tenant(store, "old-kg");
        for (String weight : List.of("2,5", "NaN", "Infinity")) {
            String order = in("old-kg").body(order("")).post("/api/doc/CustomerOrder").then().statusCode(201).extract().path("name");
            stored("old-kg", "data || '{\"weight_kg\": \"" + weight + "\"}'", "name = '" + order + "'");
            String waybill = in("old-kg").post("/api/doc/CustomerOrder/" + order + "/submit").then().statusCode(200)
                    .body("data.weight_kg", equalTo(weight)).extract().path("data.waybill");
            in("old-kg").get("/api/doc/Waybill/" + waybill).then().statusCode(200).body("data.declared_weight_kg", nullValue());
        }
    }

    @Test
    @TestSecurity(user = "u-lan", roles = "/tenants/old-rate/hr")
    void payrollRunsOverNumbersThatWereNeverChecked() throws Exception {
        HrmFixtures.tenant(store, "old-rate");
        TenantContext.run("old-rate", () -> {
            for (String day : List.of("2026-09-01", "2026-09-02")) {
                String name = store.insert("Attendance", Map.of("employee", "NV001", "attendance_date", day, "status", "Present", "delivered_pieces", 10), "fixture").name();
                store.submit("Attendance", name);
            }
        });
        stored("old-rate", "data || '{\"delivered_pieces\": \"Infinity\"}'", "doctype = 'Attendance' AND data->>'attendance_date' = '2026-09-02'");
        stored("old-rate", "data || '{\"rate\": \"none\"}'", "doctype = 'SalaryComponent' AND name = 'LUNCH'");   // a fixed amount has no use for a rate
        String run = in("old-rate").body("{\"start_date\":\"" + HrmFixtures.START + "\",\"end_date\":\"" + HrmFixtures.END + "\"}")
                .post("/api/doc/PayrollEntry").then().statusCode(201).extract().path("name");
        in("old-rate").get("/api/doc/SalarySlip?payroll_entry=" + run).then().body("$", hasSize(3))
                .body("find { it.data.employee == 'NV001' }.data.delivered_pieces", equalTo(10));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/old-cur/admin")
    void filteringByTheBaseCurrencyFindsDocumentsThatNameNone() throws Exception {
        ExpressFixtures.tenant(store, "old-cur");
        String older = in("old-cur").body(order("")).post("/api/doc/CustomerOrder").then().statusCode(201).extract().path("name");
        in("old-cur").body(order("")).post("/api/doc/CustomerOrder").then().statusCode(201);
        stored("old-cur", "data - 'currency'", "name = '" + older + "'");
        in("old-cur").queryParam("currency", "VND").get("/api/doc/CustomerOrder").then().body("$", hasSize(2)).body("data.currency", everyItem(equalTo("VND")));
        in("old-cur").queryParam("currency", "USD").get("/api/doc/CustomerOrder").then().body("$", hasSize(0));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/old-time/admin")
    void anOldDateTimeKeepsItsMomentWhenAClientWritesBackWhatItRead() throws Exception {
        TenantContext.run("old-time", () -> store.insert("TenantSettings", Map.of("time_zone", "Asia/Ho_Chi_Minh"), "fixture"));
        String name = in("old-time").body("{\"headline\":\"x\"}").post("/api/doc/TestNotice").then().statusCode(201).extract().path("name");
        stored("old-time", "data || '{\"starts_at\": \"2026-12-23T10:00:00\"}'", "name = '" + name + "'");
        String read = in("old-time").get("/api/doc/TestNotice/" + name).then().body("data.starts_at", equalTo("2026-12-23T10:00:00Z")).extract().path("data.starts_at");
        in("old-time").body(Map.of("starts_at", read)).put("/api/doc/TestNotice/" + name).then().statusCode(200).body("data.starts_at", equalTo("2026-12-23T10:00:00Z"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/old-base/admin")
    void theBaseCurrencyIsComparedWithTheDatabaseAndNotWithACopy() throws Exception {
        ExpressFixtures.tenant(store, "old-base");
        in("old-base").body("{\"base_currency\":\"VND\"}").post("/api/doc/TenantSettings").then().statusCode(201);
        TenantContext.run("old-base", () -> {
            ledger.post("Test", "OB-1", LocalDate.of(2026, 3, 1), List.of(GeneralLedger.Entry.debit("112", null, BigDecimal.TEN),
                    GeneralLedger.Entry.credit("511", null, BigDecimal.TEN)), "opening");
            assertEquals("VND", profile.baseCurrency().getCurrencyCode());   // now cached here
        });
        stored("old-base", "data || '{\"base_currency\": \"USD\"}'", "doctype = 'TenantSettings'");   // another pod's change
        in("old-base").body("{\"base_currency\":\"VND\"}").put("/api/doc/TenantSettings/settings").then().statusCode(422)
                .body("details[0].code", equalTo("tenant.currency.in-use"));
    }
}
