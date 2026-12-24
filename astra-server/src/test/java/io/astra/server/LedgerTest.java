package io.astra.server;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.ledger.LedgerPartitions;
import io.astra.doctype.ledger.LedgerStore;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.ledger.GeneralLedger.Entry;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The append-only general ledger: postings from the courier flow, reversals, COD payouts, maker/checker. */
@QuarkusTest
class LedgerTest {

    private static final String ORDER = "{\"customer\":\"C001\",\"receiver_name\":\"A\",\"receiver_phone\":\"0901234567\","
            + "\"receiver_address\":\"x\",\"zone\":\"Domestic\",\"service\":\"Express\",\"weight_kg\":2.2,\"cod_amount\":500000}";

    @Inject DocumentStore store;
    @Inject GeneralLedger ledger;
    @Inject LedgerStore books;
    @Inject TenantTransactions tx;
    @Inject BusinessClock clock;
    @Inject AgroalDataSource dataSource;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/gl-order/admin")
    void submitPostsTheFeeAndCancelPostsTheReversal() {
        ExpressFixtures.tenant(store, "gl-order");
        String order = in("gl-order").body(ORDER).post("/api/doc/CustomerOrder").then().statusCode(201).extract().path("name");
        in("gl-order").post("/api/doc/CustomerOrder/" + order + "/submit").then().statusCode(200);

        in("gl-order").get("/api/ledger/entries?voucher_no=" + order).then().statusCode(200).body("$", hasSize(2))
                .body("find { it.account == '131' }.debit", equalTo(73000.0f))
                .body("find { it.account == '511' }.credit", equalTo(73000.0f))
                .body("[0].partition", containsString("astra_ledger_"));

        in("gl-order").post("/api/doc/CustomerOrder/" + order + "/cancel").then().statusCode(200);
        in("gl-order").get("/api/ledger/entries?voucher_no=" + order).then().body("$", hasSize(4))
                .body("is_reversal", hasItem(true));
        in("gl-order").get("/api/ledger/trial-balance").then().statusCode(200)
                .body("find { it.account == '131' }.balance", equalTo(0.0f));
    }

    @Test
    @TestSecurity(user = "u-khoa", roles = "/tenants/gl-cod/accountant")
    void deliveryRecordsCodAndPayoutsAreCappedAndCheckedByAnotherAccountant() {
        deliveredOrder("gl-cod");
        in("gl-cod").get("/api/ledger/trial-balance").then()
                .body("find { it.account == '3388' }.balance", equalTo(-500000.0f))
                .body("find { it.account == '1388' }.balance", equalTo(500000.0f));

        in("gl-cod").body("{\"customer\":\"C001\",\"amount\":900000}").post("/api/doc/CODRemittance").then().statusCode(422)
                .body("errors[0]", containsString("exceeds the COD owed to C001 (500000"));
        String payout = in("gl-cod").body("{\"customer\":\"C001\",\"amount\":500000,\"bank_reference\":\"VCB-001\"}")
                .post("/api/doc/CODRemittance").then().statusCode(201).body("data.outstanding", equalTo(500000))
                .extract().path("name");
        in("gl-cod").post("/api/doc/CODRemittance/" + payout + "/submit").then().statusCode(403)
                .body("error", containsString("segregation of duties"));
    }

    @Test
    @TestSecurity(user = "u-thu", roles = "/tenants/gl-check/accountant")
    void aSecondAccountantApprovesThePayout() {
        deliveredOrder("gl-check");
        String payout = TenantContext.call("gl-check", () -> store.insert("CODRemittance",
                Map.of("customer", "C001", "amount", 500000), "u-khoa").name());
        in("gl-check").post("/api/doc/CODRemittance/" + payout + "/submit").then().statusCode(200).body("docstatus", equalTo(1));
        in("gl-check").get("/api/ledger/trial-balance").then()
                .body("find { it.account == '3388' }.balance", equalTo(0.0f))
                .body("find { it.account == '112' }.balance", equalTo(-500000.0f));
    }

    @Test
    void unbalancedVouchersAndUnknownAccountsAreRefused() {
        ExpressFixtures.tenant(store, "gl-rules");
        TenantContext.run("gl-rules", () -> {
            assertThrows(DocValidationException.class, () -> ledger.post("JournalEntry", "JE-1", LocalDate.now(), List.of(
                    Entry.debit("131", null, new BigDecimal("10")), Entry.credit("511", null, new BigDecimal("9"))), null));
            assertThrows(DocValidationException.class, () -> ledger.post("JournalEntry", "JE-2", LocalDate.now(), List.of(
                    Entry.debit("999", null, BigDecimal.TEN), Entry.credit("511", null, BigDecimal.TEN)), null));
        });
    }

    @Test
    void theLedgerIsAppendOnlyEvenForItsOwner() throws SQLException {
        ExpressFixtures.tenant(store, "gl-sql");
        TenantContext.run("gl-sql", () -> ledger.post("JournalEntry", "JE-1", LocalDate.now(), List.of(
                Entry.debit("131", null, BigDecimal.ONE), Entry.credit("511", null, BigDecimal.ONE)), null));
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("SELECT set_config('astra.tenant', 'gl-sql', false)");
            SQLException update = assertThrows(SQLException.class, () -> st.executeUpdate("UPDATE astra_ledger SET debit = 1000"));
            assertTrue(update.getMessage().contains("append-only"), update.getMessage());
            assertThrows(SQLException.class, () -> st.executeUpdate("DELETE FROM astra_ledger"));
            st.execute("SELECT set_config('astra.tenant', '', false)");
        }
    }

    // --- Months ---

    private void post(String voucher, LocalDate day) {
        ledger.post("JournalEntry", voucher, day, List.of(Entry.debit("131", null, BigDecimal.TEN), Entry.credit("511", null, BigDecimal.TEN)), null);
    }

    private static String partitionName(LocalDate day) { return "astra_ledger_" + day.format(DateTimeFormatter.ofPattern("yyyy_MM")); }

    private String partitionOf(String voucher) { return books.entries(voucher, null, 1).getFirst().get("partition").toString(); }

    private boolean exists(String table) {
        return tx.inTenantTx(conn -> {
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT to_regclass('" + table + "') IS NOT NULL")) {
                rs.next();
                return rs.getBoolean(1);
            }
        });
    }

    private static String refusal(Runnable work) {
        return assertThrows(DocValidationException.class, work::run).messages().getFirst().code();
    }

    /** Runs each piece of work in a thread of its own and returns what they answered, in order. */
    private static List<String> atOnce(List<Callable<String>> work) throws Exception {
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> running = new ArrayList<>();
            for (Callable<String> w : work) running.add(threads.submit(w));
            List<String> answers = new ArrayList<>();
            for (Future<String> f : running) answers.add(f.get(60, TimeUnit.SECONDS));
            return answers;
        }
    }

    /** The first posting of a month creates a table while its transaction is open; that must stop nobody but who needs the same table. */
    @Test
    void aNewMonthHoldsUpNobodyElse() throws Exception {
        ExpressFixtures.tenant(store, "gl-month-a");
        ExpressFixtures.tenant(store, "gl-month-b");
        LocalDate month = LocalDate.now().minusYears(8);
        TenantContext.run("gl-month-b", () -> post("BEFORE", LocalDate.now()));
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch created = new CountDownLatch(1);
        CountDownLatch others = new CountDownLatch(1);
        Callable<String> openReader = () -> TenantContext.call("gl-month-b", () -> tx.inTenantTx(conn -> {
            books.trialBalance();
            reading.countDown();
            return created.await(20, TimeUnit.SECONDS) ? "read" : "the reader held the new month up";
        }));
        Callable<String> opener = () -> TenantContext.call("gl-month-a", () -> tx.inTenantTx(conn -> {
            reading.await();
            assertEquals(false, exists(partitionName(month)), "the month must be new");
            post("FIRST", month);
            created.countDown();
            return others.await(20, TimeUnit.SECONDS) ? "posted" : "the new month held the others up";
        }));
        Callable<String> otherTenant = () -> TenantContext.call("gl-month-b", () -> tx.inTenantTx(conn -> {
            created.await();
            books.trialBalance();
            post("OTHER", LocalDate.now());
            ledger.reverse("JournalEntry", "OTHER");
            others.countDown();
            return "went on";
        }));
        Callable<String> sameMonth = () -> TenantContext.call("gl-month-b", () -> tx.inTenantTx(conn -> {
            created.await();
            post("SAME", month);   // waits for the table, then uses it
            return "posted";
        }));
        assertEquals(List.of("read", "posted", "went on", "posted"), atOnce(List.of(openReader, opener, otherTenant, sameMonth)));
        TenantContext.run("gl-month-a", () -> assertEquals(partitionName(month), partitionOf("FIRST")));
        TenantContext.run("gl-month-b", () -> assertEquals(partitionName(month), partitionOf("SAME")));
    }

    @Test
    void aMonthWhoseCreatorRolledBackIsCreatedAgain() {
        ExpressFixtures.tenant(store, "gl-rollback");
        LocalDate month = LocalDate.now().minusYears(7);
        TenantContext.run("gl-rollback", () -> {
            assertThrows(IllegalStateException.class, () -> tx.inTenantTx(conn -> {
                post("GONE", month);
                throw new IllegalStateException("the document fails after its posting");
            }));
            assertEquals(false, exists(partitionName(month)));
            assertEquals(List.of(), books.entries("GONE", null, 10));
            post("KEPT", month);
            assertEquals(partitionName(month), partitionOf("KEPT"));
        });
    }

    @Test
    void noPartitionCanBeTruncatedOrReadAcrossTenants() throws SQLException {
        ExpressFixtures.tenant(store, "gl-part-a");
        ExpressFixtures.tenant(store, "gl-part-b");
        LocalDate late = LocalDate.now().plusMonths(9);   // a partition made by a posting, not at startup
        TenantContext.run("gl-part-a", () -> post("A1", late));
        TenantContext.run("gl-part-b", () -> { post("B1", late); post("B2", late); });
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("SELECT set_config('astra.tenant', 'gl-part-a', false)");
            try {
                List<String> tables = new ArrayList<>(List.of("astra_ledger"));
                try (ResultSet rs = st.executeQuery("SELECT inhrelid::regclass::text FROM pg_inherits WHERE inhparent = 'astra_ledger'::regclass")) {
                    while (rs.next()) tables.add(rs.getString(1));
                }
                assertTrue(tables.contains(partitionName(late)) && tables.contains(partitionName(LocalDate.now())), "partitions: " + tables);
                for (String table : tables) {
                    SQLException truncate = assertThrows(SQLException.class, () -> st.executeUpdate("TRUNCATE " + table), table);
                    assertTrue(truncate.getMessage().contains("append-only"), truncate.getMessage());
                    try (ResultSet rs = st.executeQuery("SELECT c.relrowsecurity AND c.relforcerowsecurity AND (SELECT count(*) FROM pg_policy WHERE polrelid = c.oid) = 1, "
                            + "(SELECT count(*) FROM " + table + " WHERE tenant_id <> 'gl-part-a') FROM pg_class c WHERE c.oid = '" + table + "'::regclass")) {
                        rs.next();
                        assertTrue(rs.getBoolean(1), "row-level security of " + table);
                        assertEquals(0, rs.getInt(2), table);
                    }
                }
                try (ResultSet rs = st.executeQuery("SELECT count(*) FROM " + partitionName(late))) {
                    rs.next();
                    assertEquals(2, rs.getInt(1), "the tenant's own entries");
                }
                assertThrows(SQLException.class, () -> st.executeUpdate("DELETE FROM " + partitionName(late)));
                SQLException planted = assertThrows(SQLException.class, () -> st.executeUpdate("INSERT INTO " + partitionName(late)
                        + " (id, tenant_id, posting_date, account, debit, voucher_type, voucher_no, posted_by) VALUES (1, 'gl-part-b', '" + late + "', '131', 1, 'X', 'X', 'x')"));
                assertTrue(planted.getMessage().contains("row-level security"), planted.getMessage());
            } finally {
                st.execute("SELECT set_config('astra.tenant', '', false)");
            }
        }
    }

    @Test
    void aMistypedYearIsRefused() {
        ExpressFixtures.tenant(store, "gl-dates");
        TenantContext.run("gl-dates", () -> {
            LocalDate today = clock.today();
            for (LocalDate day : List.of(today.minusYears(10).minusDays(1), today.plusYears(1).plusDays(1), LocalDate.of(202, 6, 12), LocalDate.of(20261, 2, 24))) {
                assertEquals("ledger.date.out-of-range", refusal(() -> post("V", day)), day.toString());
            }
            post("V1", today.minusYears(10));
            post("V2", today.plusYears(1));
            assertEquals(partitionName(today.minusYears(10)), partitionOf("V1"));
            assertEquals(partitionName(today.plusYears(1)), partitionOf("V2"));
        });
    }

    /** The limits count from the tenant's day, which is one ahead of or behind the server's in part of every day. */
    @Test
    void theDateLimitsFollowTheTenantsOwnDay() {
        limits("gl-hcm", "Asia/Ho_Chi_Minh", "2026-12-31T18:30:00Z", LocalDate.of(2027, 1, 1));
        limits("gl-ny", "America/New_York", "2027-01-01T02:00:00Z", LocalDate.of(2026, 12, 31));
    }

    private void limits(String tenant, String zone, String now, LocalDate today) {
        ExpressFixtures.tenant(store, tenant);
        QuarkusMock.installMockForType(Clock.fixed(Instant.parse(now), ZoneOffset.UTC), Clock.class);
        TenantContext.run(tenant, () -> {
            store.insert("TenantSettings", Map.of("time_zone", zone), "fixture");
            assertEquals(today, clock.today());
            assertEquals("ledger.date.out-of-range", refusal(() -> post("V", today.minusYears(10).minusDays(1))));
            assertEquals("ledger.date.out-of-range", refusal(() -> post("V", today.plusYears(1).plusDays(1))));
            post("FIRST", today.minusYears(10));
            post("LAST", today.plusYears(1));
        });
    }

    /** What a pod of an older version can leave behind is repaired, without waiting long for whoever is posting. */
    @Test
    void aMonthWithoutItsTruncateTriggerGetsItOnceNobodyPosts() throws Exception {
        ExpressFixtures.tenant(store, "gl-repair");
        LocalDate month = LocalDate.now().minusYears(6);
        TenantContext.run("gl-repair", () -> {
            post("V1", month);
            tx.inTenantTx(conn -> {
                try (Statement st = conn.createStatement()) {
                    return st.execute("DROP TRIGGER astra_ledger_no_truncate ON " + partitionName(month));
                }
            });
            tx.inTenantTx(conn -> {
                post("OPEN", month);
                LedgerPartitions.protectMonths(dataSource);   // gives up, and the posting goes on
                return null;
            });
            assertEquals(false, refusesTruncate(partitionName(month)));
            tx.inTenantTx(conn -> {
                LedgerPartitions.protectMonths(dataSource);
                return null;
            });
            assertTrue(refusesTruncate(partitionName(month)));
            assertEquals(2, books.entries("V1", null, 10).size());
        });
    }

    private boolean refusesTruncate(String table) {
        return tx.inTenantTx(conn -> {
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid = '" + table + "'::regclass AND tgname = 'astra_ledger_no_truncate')")) {
                rs.next();
                return rs.getBoolean(1);
            }
        });
    }

    /** Entries older than the limit exist: they were posted before there was one, or years ago. Their reversal is dated today. */
    @Test
    void aVoucherFromBeforeTheLimitCanBeReversed() {
        ExpressFixtures.tenant(store, "gl-old");
        TenantContext.run("gl-old", () -> {
            LocalDate old = clock.today().minusYears(12);
            tx.inTenantTx(conn -> {
                books.ensurePartition(conn, old);
                try (Statement st = conn.createStatement()) {
                    return st.executeUpdate(("INSERT INTO astra_ledger (tenant_id, posting_date, account, debit, credit, voucher_type, voucher_no, posted_by) VALUES "
                            + "('gl-old', '%1$s', '131', 10, 0, 'JournalEntry', 'JE-OLD', 'u'), ('gl-old', '%1$s', '511', 0, 10, 'JournalEntry', 'JE-OLD', 'u')").formatted(old));
                }
            });
            ledger.reverse("JournalEntry", "JE-OLD");
            assertEquals(partitionName(clock.today()), partitionOf("JE-OLD"));
            assertEquals(0, ledger.balance("131", null).signum());
        });
    }

    /** A submitted order whose waybill went all the way to Delivered, as admin through the kernel. */
    private void deliveredOrder(String tenant) {
        ExpressFixtures.tenant(store, tenant);
        TenantContext.run(tenant, () -> {
            String order = store.insert("CustomerOrder", Map.of("customer", "C001", "receiver_name", "A",
                    "receiver_phone", "0901234567", "receiver_address", "x", "weight_kg", 1, "cod_amount", 500000), "u-admin").name();
            String waybill = store.submit("CustomerOrder", order).orElseThrow().getString("waybill");
            for (Map<String, Object> scan : List.<Map<String, Object>>of(Map.of("ops_status", "Picked Up"),
                    Map.of("ops_status", "At Hub", "current_hub", "HCM"), Map.of("ops_status", "Out for Delivery"),
                    Map.of("ops_status", "Delivered"))) {
                store.update("Waybill", waybill, scan);
            }
        });
    }
}
