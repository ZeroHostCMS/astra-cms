package io.astra.server;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.store.DocumentStore;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Currency;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Every amount has a currency, and is held to what that currency can express. */
@QuarkusTest
class CurrencyFieldTest {

    @Inject DocumentStore store;
    @Inject AgroalDataSource dataSource;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private static String order(String extra) {
        return "{\"customer\":\"C001\",\"receiver_name\":\"A\",\"receiver_phone\":\"0901234567\",\"receiver_address\":\"x\",\"weight_kg\":1," + extra + "}";
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/cur-a/admin")
    void amountsHaveTheDecimalsOfTheirCurrency() {
        ExpressFixtures.tenant(store, "cur-a");
        in("cur-a").body(order("\"cod_amount\":1000.5")).post("/api/doc/CustomerOrder").then().statusCode(422)
                .body("details[0].code", equalTo("doctype.field.too-precise")).body("errors[0]", containsString("VND"));
        in("cur-a").body(order("\"cod_amount\":10,\"currency\":\"XXX\"")).post("/api/doc/CustomerOrder").then().statusCode(422)
                .body("details[0].code", equalTo("money.currency.unknown"));
        in("cur-a").body(order("\"cod_amount\":12.34,\"currency\":\"USD\"")).post("/api/doc/CustomerOrder").then().statusCode(422)
                .body("details[0].code", equalTo("money.rate.missing"));
        in("cur-a").body("{\"from_currency\":\"USD\",\"to_currency\":\"VND\",\"rate\":25400,\"effective_date\":\"2020-01-01\"}")
                .post("/api/doc/ExchangeRate").then().statusCode(201).body("name", equalTo("USD-VND-2020-01-01"));
        // Domestic, 1 kg: 30,000 ₫ + 5,000 ₫ for the COD = 1.18 + 0.20 USD
        in("cur-a").body(order("\"cod_amount\":12.34,\"currency\":\"USD\"")).post("/api/doc/CustomerOrder").then().statusCode(201)
                .body("data.cod_amount", equalTo(12.34f)).body("data.currency", equalTo("USD")).body("data.shipping_fee", equalTo(1.38f))
                .body("data.price_breakdown.amount", equalTo(List.of(1.18f, 0.2f)));
        in("cur-a").body(order("\"cod_amount\":2500,\"currency\":\"USD\"")).post("/api/doc/CustomerOrder").then().statusCode(422)
                .body("details[0].code", equalTo("express.order.cod"));
        in("cur-a").body(order("\"cod_amount\":\"a lot\"")).post("/api/doc/CustomerOrder").then().statusCode(422)
                .body("details[0].code", equalTo("doctype.field.not-an-amount"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/cur-b/admin")
    void threeDecimalsAreKeptInTheDocumentAndInTheIndexedColumn() throws Exception {
        ExpressFixtures.tenant(store, "cur-b");
        in("cur-b").body("{\"customer\":\"C001\",\"currency\":\"KWD\",\"amount\":1.234}").post("/api/doc/TestParcel").then().statusCode(201)
                .body("data.amount", equalTo(1.234f));
        in("cur-b").queryParam("amount__gt", "1.233").queryParam("amount__lt", "1.235").get("/api/doc/TestParcel").then().body("size()", equalTo(1));
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SELECT set_config('astra.tenant', 'cur-b', true)");
            try (ResultSet rs = st.executeQuery("SELECT m4_amount FROM astra_doc_txn WHERE doctype = 'TestParcel'")) {
                rs.next();
                assertEquals(12_340L, rs.getLong(1));
            }
            c.rollback();
        }
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/cur-c/admin")
    void documentsFromBeforeTheFieldAreInTheBaseCurrency() throws Exception {
        ExpressFixtures.tenant(store, "cur-c");
        String name = in("cur-c").body(order("\"cod_amount\":100000")).post("/api/doc/CustomerOrder").then().statusCode(201).extract().path("name");
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SELECT set_config('astra.tenant', 'cur-c', true)");
            assertEquals(1, st.executeUpdate("UPDATE astra_doc SET data = data - 'currency' WHERE name = '" + name + "'"));
            c.commit();
        }
        in("cur-c").get("/api/doc/CustomerOrder/" + name).then().body("data.currency", equalTo("VND"));
        TenantContext.run("cur-c", () -> assertEquals(Money.ofMinor(100_000, Currency.getInstance("VND")),
                store.get("CustomerOrder", name).orElseThrow().money("cod_amount")));
        in("cur-c").post("/api/doc/CustomerOrder/" + name + "/submit").then().statusCode(200).body("data.currency", equalTo("VND"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/cur-d/admin")
    void metadataSaysWhereACurrencyComesFrom() {
        in("cur-d").get("/api/doctype/CustomerOrder").then()
                .body("fields.find { it.name == 'cod_amount' }.currencyField", equalTo("currency"))
                .body("fields.find { it.name == 'currency' }.type", equalTo("CURRENCY_CODE"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/cur-e/admin")
    void aCurrencyFieldPointsAtACodeOrNamesARealOne() {
        String overlay = "fields: { add: [ { name: insured, type: Currency, %s } ] }";
        put(overlay.formatted("currency-field: note")).statusCode(422).body("details[0].code", equalTo("doctype.field.currency-field-type"));
        put(overlay.formatted("currency: ABC")).statusCode(422);
        put(overlay.formatted("currency: USD")).statusCode(200);
        in("cur-e").get("/api/doctype/CustomerOrder").then().body("fields.find { it.name == 'insured' }.currency", equalTo("USD"))
                .body("fields.find { it.name == 'insured' }.fractionDigits", equalTo(2));
    }

    private static io.restassured.response.ValidatableResponse put(String overlay) {
        return given().header("X-Astra-Tenant", "cur-e").contentType("application/yaml").body(overlay.getBytes(java.nio.charset.StandardCharsets.UTF_8)).put("/api/overlay/CustomerOrder").then();
    }

    @Test
    void moneyOnlyAddsUpInOneCurrency() {
        Currency usd = Currency.getInstance("USD");
        Money price = Money.ofMinor(1234, usd);
        assertEquals("12.34 USD", price.toString());
        assertEquals(1240, price.plus(Money.ofMinor(6, usd)).minorUnits());
        assertThrows(InvalidArgumentException.class, () -> price.plus(Money.ofMinor(1, Currency.getInstance("VND"))));
        assertThrows(InvalidArgumentException.class, () -> new Money(new BigDecimal("0.001"), usd));
    }
}
