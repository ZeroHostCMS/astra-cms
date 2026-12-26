package io.astra.server;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.MaterialisedProjections;
import io.astra.doctype.store.MonthPartitions;
import io.astra.doctype.store.ProjectionIndexer;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Storage layouts: a materialised Currency column (CustomerOrder.cod_amount, projected: materialised) that range
 * filters use through an index under row-level security; and month partitioning (TestParcel, partition: month),
 * with lookups by a dated series name skipping older months, names checked across months, and documents stored
 * before partitioning moved into their month.
 */
@QuarkusTest
class StorageLayoutTest {

    private static final String ORDER = "{\"customer\":\"C001\",\"receiver_name\":\"Le Thi C\",\"receiver_phone\":\"0912345678\","
            + "\"receiver_address\":\"5 Hang Bai, Ha Noi\",\"zone\":\"Domestic\",\"weight_kg\":1.0,\"cod_amount\":%s}";

    @Inject DocumentStore store;
    @Inject AgroalDataSource dataSource;
    @Inject MaterialisedProjections materialised;
    @Inject MonthPartitions partitions;
    @Inject ProjectionIndexer indexer;
    @Inject TenantTransactions transactions;

    private static RequestSpecification as(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/st-range/admin")
    void codRangeFiltersUseTheMaterialisedColumn() throws Exception {
        String t = "st-range";
        ExpressFixtures.tenant(store, t);
        for (String cod : List.of("0", "500000", "1200000")) {
            as(t).body(ORDER.formatted(cod)).post("/api/doc/CustomerOrder").then().statusCode(201);
        }
        as(t).queryParam("cod_amount__gt", "600000").get("/api/doc/CustomerOrder").then().statusCode(200)
                .body("size()", equalTo(1)).body("[0].data.cod_amount", equalTo(1200000));
        as(t).queryParam("cod_amount__gte", "500000").get("/api/doc/CustomerOrder").then().statusCode(200).body("size()", equalTo(2));
        as(t).queryParam("cod_amount", "0").get("/api/doc/CustomerOrder").then().statusCode(200).body("size()", equalTo(1));
        as(t).queryParam("weight_kg__gt", "1").get("/api/doc/CustomerOrder").then().statusCode(422)
                .body("errors[0]", containsString("projected: materialised"));
        as(t).queryParam("cod_amount__gt", "lots").get("/api/doc/CustomerOrder").then().statusCode(422);

        try (Connection c = tenantConnection(t); Statement st = c.createStatement()) {
            // Currency is stored in ten-thousandths, computed by the trigger.
            try (ResultSet rs = st.executeQuery("SELECT m4_cod_amount FROM astra_doc WHERE doctype = 'CustomerOrder' ORDER BY 1")) {
                rs.next(); assertEquals(0L, rs.getLong(1));
                rs.next(); assertEquals(5_000_000_000L, rs.getLong(1));
                rs.next(); assertEquals(12_000_000_000L, rs.getLong(1));
            }
            st.execute("SET LOCAL enable_seqscan = off");
            String plan = plan(st, "SELECT * FROM astra_doc WHERE doctype = 'CustomerOrder' AND m4_cod_amount > 6000000000");
            assertTrue(plan.contains("astra_doc_pm4_cod_amount") && plan.contains("Index Cond"), plan);
            c.rollback();
        }
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/st-backfill/admin")
    void backfillRestoresTheColumnForRowsWrittenBeforeIt() throws Exception {
        String t = "st-backfill";
        ExpressFixtures.tenant(store, t);
        as(t).body(ORDER.formatted("750000")).post("/api/doc/CustomerOrder").then().statusCode(201);
        try (Connection c = tenantConnection(t); Statement st = c.createStatement()) {
            // Setting only the column does not fire the trigger (it runs on changes of data): a row as it was
            // before the field was materialised.
            st.executeUpdate("UPDATE astra_doc SET m4_cod_amount = NULL WHERE doctype = 'CustomerOrder'");
            c.commit();
        }
        materialised.refill("astra_doc", "cod_amount");
        try (Connection c = tenantConnection(t); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT m4_cod_amount FROM astra_doc WHERE doctype = 'CustomerOrder'")) {
            rs.next();
            assertEquals(7_500_000_000L, rs.getLong(1));
            c.rollback();
        }
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/st-month/admin")
    void partitionedDocumentsLiveInTheirMonthAndAreFoundByName() throws Exception {
        String t = "st-month";
        ExpressFixtures.tenant(store, t);
        String today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).format(DateTimeFormatter.ofPattern("yyyy_MM"));
        String name = as(t).body("{\"customer\":\"C001\",\"amount\":125000}").post("/api/doc/TestParcel")
                .then().statusCode(201).body("name", org.hamcrest.Matchers.startsWith("PCL-")).extract().path("name");

        try (Connection c = tenantConnection(t); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT tableoid::regclass::text, m4_amount FROM astra_doc_txn WHERE name = '" + name + "'")) {
                rs.next();
                assertEquals("astra_doc_txn_" + today, rs.getString(1));
                assertEquals(1_250_000_000L, rs.getLong(2));
            }
            // An old parcel in an old month, and one named on an old day but created now (an amendment, say):
            // lookups that skip months older than the name's date must still find both.
            st.executeUpdate("INSERT INTO astra_doc_txn (tenant_id, doctype, name, owner, data, created_at, modified_at) VALUES "
                    + "('" + t + "', 'TestParcel', 'PCL-20250115-0000099', 'old', '{\"customer\":\"C001\",\"amount\":1}', '2025-01-15 09:00+07', '2025-01-15 09:00+07'), "
                    + "('" + t + "', 'TestParcel', 'PCL-20250115-0000099-1', 'old', '{\"customer\":\"C001\",\"amount\":2}', now(), now())");
            c.commit();
        }
        partitions.ensurePartitions();
        as(t).get("/api/doc/TestParcel/PCL-20250115-0000099").then().statusCode(200).body("data.amount", equalTo(1));
        as(t).get("/api/doc/TestParcel/PCL-20250115-0000099-1").then().statusCode(200).body("data.amount", equalTo(2));
        // Updates find the old document too, and a Link to it resolves.
        as(t).body("{\"amount\":3}").put("/api/doc/TestParcel/PCL-20250115-0000099").then().statusCode(200).body("data.amount", equalTo(3));
        as(t).body("{\"customer\":\"C001\",\"parcel\":\"PCL-20250115-0000099\"}").post("/api/doc/TestParcel").then().statusCode(201);
        as(t).body("{\"customer\":\"C001\",\"parcel\":\"PCL-20250115-0000098\"}").post("/api/doc/TestParcel").then().statusCode(422);
        as(t).queryParam("amount__gte", "100000").get("/api/doc/TestParcel").then().statusCode(200)
                .body("name", hasItem(name)).body("size()", equalTo(1));
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/st-unique/admin")
    void chosenNamesAreUniqueAcrossMonths() throws Exception {
        String t = "st-unique";
        try (Connection c = tenantConnection(t); Statement st = c.createStatement()) {
            st.executeUpdate("INSERT INTO astra_doc_txn (tenant_id, doctype, name, owner, data, created_at) VALUES "
                    + "('" + t + "', 'TestParcelCode', 'X-1', 'old', '{\"code\":\"X-1\"}', '2025-01-10 09:00+07')");
            c.commit();
        }
        // PostgreSQL's unique key holds created_at, so only the kernel's check stops a duplicate in another month.
        as(t).body("{\"code\":\"X-1\"}").post("/api/doc/TestParcelCode").then().statusCode(422)
                .body("errors", hasItem("TestParcelCode 'X-1' already exists"));
        as(t).body("{\"code\":\"X-2\"}").post("/api/doc/TestParcelCode").then().statusCode(201);
        for (String name : List.of("Trả 50 %", "ă;c=1", "a/b?c#d+e")) {   // the address of a new document leads to it
            String location = as(t).body("{\"code\":\"" + name + "\"}").post("/api/doc/TestParcelCode").then().statusCode(201).extract().header("Location");
            as(t).urlEncodingEnabled(false).get(location).then().statusCode(200).body("name", equalTo(name));
        }
    }

    @Test
    void ofTwoDocumentsCreatedAtOnceOneGetsTheName() throws Exception {
        String t = "st-unique-race";
        CountDownLatch created = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> first = threads.submit(() -> TenantContext.call(t, () -> transactions.inTenantTx(conn -> {
                String name = store.insert("TestParcelCode", Map.of("code", "Y-1"), "one").name();
                created.countDown();
                awaitWaiter(conn);   // not committed yet: the other one waits for the name and has not seen it
                return name;
            })));
            Future<String> second = threads.submit(() -> TenantContext.call(t, () -> {
                assertTrue(created.await(30, TimeUnit.SECONDS));
                return assertThrows(DocValidationException.class, () -> store.insert("TestParcelCode", Map.of("code", "Y-1"), "two"))
                        .messages().getFirst().code();
            }));
            assertEquals("Y-1", first.get());
            assertEquals("doc.already-exists", second.get());
        }
        assertEquals(1, TenantContext.call(t, () -> store.find("TestParcelCode", Map.of("code", "Y-1"), 10).size()));
    }

    @Test
    void ofTwoAmendmentsMadeAtOnceOneGetsTheName() throws Exception {
        String t = "st-amend-race";
        ExpressFixtures.tenant(store, t);
        String cancelled = TenantContext.call(t, () -> {
            String name = store.insert("TestParcel", Map.of("customer", "C001"), "one").name();
            store.submit("TestParcel", name).orElseThrow();
            return store.cancel("TestParcel", name).orElseThrow().name();
        });
        CountDownLatch amended = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> first = threads.submit(() -> TenantContext.call(t, () -> transactions.inTenantTx(conn -> {
                String name = store.amend("TestParcel", cancelled, "one").orElseThrow().name();
                amended.countDown();
                awaitWaiter(conn);
                return name;
            })));
            Future<String> second = threads.submit(() -> TenantContext.call(t, () -> {
                assertTrue(amended.await(30, TimeUnit.SECONDS));
                return assertThrows(DocValidationException.class, () -> store.amend("TestParcel", cancelled, "two")).messages().getFirst().code();
            }));
            assertEquals(cancelled + "-1", first.get());
            assertEquals("doc.already-exists", second.get());
        }
        try (Connection c = tenantConnection(t); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM astra_doc_txn WHERE amended_from = '" + cancelled + "'")) {
            rs.next();
            assertEquals(1, rs.getInt(1));
            c.rollback();
        }
    }

    /** Until somebody waits for an advisory lock that this connection holds. */
    private static void awaitWaiter(Connection conn) throws Exception {
        for (int i = 0; i < 200; i++) {
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM pg_locks w JOIN pg_locks h "
                    + "USING (locktype, database, classid, objid, objsubid) WHERE w.locktype = 'advisory' AND NOT w.granted AND h.granted AND h.pid = pg_backend_pid()")) {
                rs.next();
                if (rs.getInt(1) > 0) return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("nobody waited for the name");
    }

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/st-move/admin")
    void documentsStoredBeforePartitioningAreMovedToTheirMonth() throws Exception {
        String t = "st-move";
        ExpressFixtures.tenant(store, t);
        try (Connection c = tenantConnection(t);
             PreparedStatement ps = c.prepareStatement("INSERT INTO astra_doc (tenant_id, doctype, name, owner, data, created_at, modified_at) "
                     + "VALUES (?, 'TestParcel', 'PCL-20250215-LEGACY', 'old-kernel', '{\"customer\":\"C001\",\"amount\":10}'::jsonb, "
                     + "'2025-02-15 10:00+07', '2025-02-15 10:00+07')")) {
            ps.setString(1, t);
            ps.executeUpdate();
            c.commit();
        }
        partitions.moveExistingDocuments();

        as(t).get("/api/doc/TestParcel/PCL-20250215-LEGACY").then().statusCode(200);
        try (Connection c = tenantConnection(t); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT tableoid::regclass::text, m4_amount FROM astra_doc_txn WHERE name = 'PCL-20250215-LEGACY'")) {
                rs.next();
                assertEquals("astra_doc_txn_2025_02", rs.getString(1), "moved into its own month, not the default partition");
                assertEquals(100_000L, rs.getLong(2), "the trigger fills the materialised column on the move");
            }
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM astra_doc WHERE name = 'PCL-20250215-LEGACY'")) {
                rs.next(); assertEquals(0, rs.getInt(1));
            }
            c.rollback();
        }
        as(t).queryParam("created_at__lt", "2025-03-01").get("/api/doc/TestParcel").then().statusCode(200)
                .body("name", hasItem("PCL-20250215-LEGACY"));
    }

    private static String plan(Statement st, String sql) throws Exception {
        StringBuilder plan = new StringBuilder();
        try (ResultSet rs = st.executeQuery("EXPLAIN " + sql)) {
            while (rs.next()) plan.append(rs.getString(1)).append('\n');
        }
        return plan.toString();
    }

    /** A transaction on the application role with the tenant bound, as the kernel opens it; the caller ends it. */
    private Connection tenantConnection(String tenant) throws Exception {
        Connection c = dataSource.getConnection();
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement("SELECT set_config('astra.tenant', ?, true)")) {
            ps.setString(1, tenant);
            ps.execute();
        }
        return c;
    }

    @Test
    void everyDocumentTableIsAnalyzedAfterAFixedNumberOfChanges() throws Exception {
        LocalDate month = LocalDate.of(2031, 3, 1);
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("SELECT astra_doc_txn_ensure_partition('" + month + "', 'UTC')");
            try (ResultSet rs = st.executeQuery("SELECT relname, coalesce(array_to_string(reloptions, ' '), '') FROM pg_class WHERE relkind = 'r' "
                    + "AND (relname = 'astra_doc' OR oid IN (SELECT inhrelid FROM pg_inherits WHERE inhparent = 'astra_doc_txn'::regclass))")) {
                List<String> tables = new ArrayList<>();
                while (rs.next()) {
                    tables.add(rs.getString(1));
                    assertTrue(rs.getString(2).contains("autovacuum_analyze_scale_factor=0 ") || rs.getString(2).endsWith("autovacuum_analyze_scale_factor=0"), rs.getString(1) + ": " + rs.getString(2));
                    assertTrue(rs.getString(2).contains("autovacuum_analyze_threshold=1000"), rs.getString(1) + ": " + rs.getString(2));
                }
                assertTrue(tables.containsAll(List.of("astra_doc", "astra_doc_txn_default", "astra_doc_txn_2031_03")), tables.toString());
            }
        }
    }

    @Test
    void aTableIsAnalyzedWhenItGotAnIndexAndOnlyThen() throws Exception {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            conn.setAutoCommit(true);
            long before = analyzed(st);
            indexer.buildMissing();   // all are there
            Thread.sleep(1_500);      // the database counts a moment later
            assertEquals(before, analyzed(st));
            st.execute("DROP INDEX astra_doc_pf_open_register");
            indexer.buildMissing();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (analyzed(st) == before && System.nanoTime() < end) Thread.sleep(100);
            assertEquals(before + 1, analyzed(st));
        }
    }

    /** How often somebody, and not autovacuum, had astra_doc analyzed. */
    private static long analyzed(Statement st) throws Exception {
        try (ResultSet rs = st.executeQuery("SELECT analyze_count FROM pg_stat_user_tables WHERE relname = 'astra_doc'")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
