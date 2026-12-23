package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.ledger.GeneralLedger.Entry;
import io.astra.spi.money.ExchangeRates;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Vouchers in another currency: kept in it, booked in the base currency, balanced and reversible in both. */
@QuarkusTest
class MultiCurrencyLedgerTest {

    private static final Currency USD = Currency.getInstance("USD");
    private static final Currency VND = Currency.getInstance("VND");
    private static final Currency KRW = Currency.getInstance("KRW");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 10);

    @Inject DocumentStore store;
    @Inject GeneralLedger ledger;
    @Inject ExchangeRates rates;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private void rate(String from, String to, Object rate, String date) {
        store.insert("ExchangeRate", Map.of("from_currency", from, "to_currency", to, "rate", rate, "effective_date", date), "fixture");
    }

    private static Money usd(String amount) { return new Money(new BigDecimal(amount), USD); }

    private static void same(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    private static String code(DocValidationException e) { return e.messages().getFirst().code(); }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/fx-a/admin")
    void aDeliveredDollarOrderIsBookedInBothCurrencies() {
        ExpressFixtures.tenant(store, "fx-a");
        String waybill = TenantContext.call("fx-a", () -> {
            rate("USD", "VND", 25400, "2020-01-01");
            String order = store.insert("CustomerOrder", Map.of("customer", "C001", "receiver_name", "A", "receiver_phone", "0901234567",
                    "receiver_address", "x", "weight_kg", 1, "currency", "USD", "cod_amount", 100), "u-admin").name();
            String w = store.submit("CustomerOrder", order).orElseThrow().getString("waybill");
            for (Map<String, Object> scan : List.<Map<String, Object>>of(Map.of("ops_status", "Picked Up"),
                    Map.of("ops_status", "At Hub", "current_hub", "HCM"), Map.of("ops_status", "Out for Delivery"), Map.of("ops_status", "Delivered"))) {
                store.update("Waybill", w, scan);
            }
            return w;
        });
        in("fx-a").queryParam("voucher_no", waybill).get("/api/ledger/entries").then().statusCode(200).body("$", hasSize(2))
                .body("find { it.account == '1388' }.currency", equalTo("USD")).body("find { it.account == '1388' }.txn_debit", equalTo(100.0f))
                .body("find { it.account == '1388' }.debit", equalTo(2540000.0f)).body("find { it.account == '1388' }.exchange_rate", equalTo(25400));
        in("fx-a").body("{\"customer\":\"C001\",\"currency\":\"USD\",\"amount\":100.01}").post("/api/doc/CODRemittance").then().statusCode(422)
                .body("details[0].code", equalTo("express.remittance.exceeds-owed"));
        in("fx-a").body("{\"customer\":\"C001\",\"amount\":1000}").post("/api/doc/CODRemittance").then().statusCode(422)
                .body("details[0].code", equalTo("express.remittance.exceeds-owed"));   // nothing was collected in VND
        in("fx-a").body("{\"customer\":\"C001\",\"currency\":\"USD\",\"amount\":40.5}").post("/api/doc/CODRemittance").then().statusCode(201)
                .body("data.outstanding", equalTo(100.0f));
        in("fx-a").get("/api/ledger/trial-balance").then().body("balance.sum()", equalTo(0.0));
    }

    @Test
    void whatRoundingLeavesGoesToTheLargestEntryOfTheSmallerSide() {
        ExpressFixtures.tenant(store, "fx-b");
        TenantContext.run("fx-b", () -> {
            rate("USD", "VND", "25400.5", "2026-01-01");
            ledger.post("JournalEntry", "JE-1", DAY, List.of(Entry.debit("131", null, usd("0.03")),
                    Entry.credit("511", null, usd("0.01")), Entry.credit("3388", "C001", usd("0.02"))), null);
            // 0.03 → 762.015 → 762; 0.01 → 254.005 → 254; 0.02 → 508.01 → 508
            same("762", ledger.balance("131", null));
            ledger.post("JournalEntry", "JE-2", DAY, USD, new BigDecimal("25450"), List.of(Entry.debit("112", null, usd("0.03")),
                    Entry.credit("511", null, usd("0.01")), Entry.credit("3388", "C001", usd("0.02"))), null);
            // 763.5 → 764 against 254.5 → 255 and 509: balanced as rounded
            ledger.post("JournalEntry", "JE-3", DAY, USD, new BigDecimal("25450"), List.of(Entry.debit("1388", null, usd("0.02")),
                    Entry.credit("511", null, usd("0.01")), Entry.credit("3388", "C002", usd("0.01"))), null);
            // 509 against 255 + 255: the debit side gets the missing đồng
            same("510", ledger.balance("1388", null));
            same("0.02", ledger.balance("1388", null, USD));
            BigDecimal all = List.of("131", "112", "1388", "511", "3388").stream().map(a -> ledger.balance(a, null)).reduce(BigDecimal.ZERO, BigDecimal::add);
            same("0", all);
        });
    }

    @Test
    void aReversalKeepsTheRateOfItsVoucher() {
        ExpressFixtures.tenant(store, "fx-c");
        TenantContext.run("fx-c", () -> {
            rate("USD", "VND", 25400, "2020-01-01");
            ledger.post("JournalEntry", "JE-1", DAY, List.of(Entry.debit("131", null, usd("10")), Entry.credit("511", null, usd("10"))), null);
            rate("USD", "VND", 26000, "2020-01-02");
            ledger.reverse("JournalEntry", "JE-1");
            for (String account : List.of("131", "511")) {
                same("0", ledger.balance(account, null));
                same("0", ledger.balance(account, null, USD));
            }
        });
    }

    @Test
    void aVoucherWithoutARateLeavesNothingBehind() {
        ExpressFixtures.tenant(store, "fx-d");
        ExpressFixtures.tenant(store, "fx-other");
        TenantContext.run("fx-other", () -> rate("USD", "VND", 25400, "2020-01-01"));   // another tenant's rate does not count
        TenantContext.run("fx-d", () -> {
            List<Entry> entries = List.of(Entry.debit("131", null, usd("10")), Entry.credit("511", null, usd("10")));
            assertEquals("money.rate.missing", code(assertThrows(DocValidationException.class, () -> ledger.post("JournalEntry", "JE-1", DAY, entries, null))));
            rate("USD", "VND", 25400, "2026-12-11");
            assertThrows(DocValidationException.class, () -> ledger.post("JournalEntry", "JE-1", DAY, entries, null));   // effective a day late
            same("0", ledger.balance("131", null));
            List<Entry> mixed = List.of(Entry.debit("131", null, usd("10")), Entry.credit("511", null, new BigDecimal("10")));
            assertEquals("ledger.voucher.mixed-currencies", code(assertThrows(DocValidationException.class,
                    () -> ledger.post("JournalEntry", "JE-1", DAY, mixed, null))));
        });
    }

    @Test
    void theRateOfADayIsTheLatestBeforeItAndInvertsExactly() {
        TenantContext.run("fx-e", () -> {
            rate("USD", "VND", 25000, "2026-01-01");
            rate("USD", "VND", "25400.25", "2026-06-01");
            assertEquals(new BigDecimal("25000"), rates.rate(USD, VND, LocalDate.of(2026, 5, 31)));
            assertEquals(new BigDecimal("25400.25"), rates.rate(USD, VND, LocalDate.of(2026, 6, 1)));
            assertEquals(BigDecimal.ONE, rates.rate(KRW, KRW, DAY));
            assertEquals(usd("4000000.00"), rates.convert(new Money(new BigDecimal("101601000000"), VND), USD, DAY));
            assertEquals("money.rate.missing", code(assertThrows(DocValidationException.class, () -> rates.rate(KRW, VND, DAY))));
        });
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/fx-f/admin")
    void ratesAreChecked() {
        String rate = "{\"from_currency\":\"USD\",\"to_currency\":\"%s\",\"rate\":%s,\"effective_date\":\"%s\"}";
        in("fx-f").body(rate.formatted("USD", "1", "2026-01-01")).post("/api/doc/ExchangeRate").then().statusCode(422).body("details[0].code", equalTo("money.rate.same-currency"));
        in("fx-f").body(rate.formatted("VND", "0", "2026-01-01")).post("/api/doc/ExchangeRate").then().statusCode(422).body("details[0].code", equalTo("money.rate.invalid"));
        in("fx-f").body(rate.formatted("VND", "25400", "soon")).post("/api/doc/ExchangeRate").then().statusCode(422).body("details[0].code", equalTo("money.rate.date"));
        in("fx-f").body(rate.formatted("VND", "25400", "2026-01-01")).post("/api/doc/ExchangeRate").then().statusCode(201).body("data.rate", equalTo("25400"));
        in("fx-f").body(rate.formatted("VND", "25500", "2026-01-01")).post("/api/doc/ExchangeRate").then().statusCode(422).body("details[0].code", equalTo("doc.already-exists"));
        in("fx-f").body("{\"to_currency\":\"KRW\"}").put("/api/doc/ExchangeRate/USD-VND-2026-01-01").then().statusCode(422).body("details[0].code", equalTo("money.rate.fixed"));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/fx-g/admin")
    void theBaseCurrencyIsFixedOnceSomethingIsPosted() {
        ExpressFixtures.tenant(store, "fx-g");
        in("fx-g").body("{\"base_currency\":\"USD\"}").post("/api/doc/TenantSettings").then().statusCode(201);
        TenantContext.run("fx-g", () -> ledger.post("JournalEntry", "JE-1", DAY,
                List.of(Entry.debit("131", null, new BigDecimal("1.50")), Entry.credit("511", null, new BigDecimal("1.50"))), null));
        in("fx-g").body("{\"base_currency\":\"VND\"}").put("/api/doc/TenantSettings/settings").then().statusCode(422)
                .body("details[0].code", equalTo("tenant.currency.in-use"));
        in("fx-g").get("/api/ledger/entries").then().body("currency", equalTo(List.of("USD", "USD"))).body("[1].txn_debit", equalTo(1.5f));
    }
}
