package io.astra.server;

import io.astra.doctype.ledger.LedgerPartitions;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The migration that ends the default partition of the general ledger, on a database of its own that holds accounts from
 * before it. Everything runs as the application role, which row-level security binds as in production.
 */
class LedgerMonthsMigrationTest {

    private static final List<String> TENANTS = List.of("mig-a", "mig-b");
    private static final String BEFORE = "11";
    private static final String AFTER = "12";

    private static GenericContainer<?> postgres;

    @BeforeAll
    static void start() {
        postgres = new GenericContainer<>("pgvector/pgvector:pg16")
                .withEnv(Map.of("POSTGRES_DB", "astra", "POSTGRES_USER", "astra", "POSTGRES_PASSWORD", "astra"))
                .withCopyFileToContainer(MountableFile.forClasspathResource("db/init-app-role.sql"), "/docker-entrypoint-initdb.d/init-app-role.sql")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2));   // the first is the server that runs the script
        postgres.start();
    }

    @AfterAll
    static void stop() {
        if (postgres != null) postgres.stop();
    }

    @BeforeEach
    void emptyDatabase() {
        flyway(AFTER).clean();
    }

    private static String url() { return "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/astra"; }

    private static Flyway flyway(String target) {
        return Flyway.configure().dataSource(url(), "astra_app", "astra_app").locations("classpath:db/migration").target(target).cleanDisabled(false).load();
    }

    private static void migrate(String target) { flyway(target).migrate(); }

    @FunctionalInterface
    private interface Work<T> { T run(Statement st) throws SQLException; }

    /** One transaction of a tenant, committed when the work succeeds. */
    private static <T> T as(String tenant, Work<T> work) throws SQLException {
        try (Connection conn = DriverManager.getConnection(url(), "astra_app", "astra_app"); Statement st = conn.createStatement()) {
            conn.setAutoCommit(false);
            st.execute("SELECT set_config('astra.tenant', '" + tenant + "', true)");
            T result = work.run(st);
            conn.commit();
            return result;
        }
    }

    private static List<String> list(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) out.add(rs.getString(1));
            return out;
        }
    }

    private static List<String> catalog(String sql) throws SQLException { return as("", st -> list(st, sql)); }

    /** A voucher of two entries in the base currency, each with a time of its own. */
    private static void post(String tenant, String day, String voucher, String amount) throws SQLException {
        as(tenant, st -> st.executeUpdate(("INSERT INTO astra_ledger (tenant_id, posting_date, account, party, debit, credit, voucher_type, voucher_no, "
                + "is_reversal, remarks, posted_by, posted_at) VALUES "
                + "('%1$s', '%2$s', '131', 'C001', %4$s, 0, 'JournalEntry', '%3$s', false, 'Bút toán', 'u-lan', timestamptz '2025-02-03 04:05:06.789012+07' + random() * interval '9 days'), "
                + "('%1$s', '%2$s', '511', NULL, 0, %4$s, 'JournalEntry', '%3$s', true, NULL, 'u-khoa', timestamptz '2025-02-03 04:05:06.789012+07' + random() * interval '9 days')")
                .formatted(tenant, day, voucher, amount)));
    }

    private static void postInDollars(String tenant, String day, String voucher) throws SQLException {
        as(tenant, st -> st.executeUpdate(("INSERT INTO astra_ledger (tenant_id, ledger, posting_date, account, debit, credit, voucher_type, voucher_no, posted_by, "
                + "currency, txn_debit, txn_credit, exchange_rate) VALUES "
                + "('%1$s', 'TAX', '%2$s', '112', 25450.1234, 0, 'JournalEntry', '%3$s', 'u-lan', 'USD', 1.0001, 0, 25447.57864213578642), "
                + "('%1$s', 'TAX', '%2$s', '511', 0, 25450.1234, 'JournalEntry', '%3$s', 'u-lan', 'USD', 0, 1.0001, 25447.57864213578642)")
                .formatted(tenant, day, voucher)));
    }

    /** Every column of every entry, each tenant's as the tenant sees them. */
    private static Map<String, List<String>> entries() throws SQLException {
        Map<String, List<String>> out = new TreeMap<>();
        for (String tenant : TENANTS) out.put(tenant, as(tenant, st -> list(st, "SELECT to_jsonb(l)::text FROM astra_ledger l ORDER BY id")));
        return out;
    }

    private static List<String> partitions() throws SQLException {
        return catalog("SELECT inhrelid::regclass::text FROM pg_inherits WHERE inhparent = 'astra_ledger'::regclass ORDER BY 1");
    }

    private static List<String> partitionsOf(String tenant, String voucher) throws SQLException {
        return as(tenant, st -> list(st, "SELECT DISTINCT tableoid::regclass::text FROM astra_ledger WHERE voucher_no = '" + voucher + "'"));
    }

    /** Row-level security, its policies, the indexes, the row trigger and the TRUNCATE trigger of a table, in one line. */
    private static String protection(String table) throws SQLException {
        return catalog("SELECT relrowsecurity || ' ' || relforcerowsecurity || ' ' || (SELECT count(*) FROM pg_policy WHERE polrelid = c.oid) || ' ' "
                + "|| (SELECT count(*) FROM pg_index WHERE indrelid = c.oid) || ' ' "
                + "|| (SELECT string_agg(tgname, ',' ORDER BY tgname) FROM pg_trigger WHERE tgrelid = c.oid) FROM pg_class c WHERE oid = '" + table + "'::regclass").getFirst();
    }

    /** Leaves the ledger as the old versions could: months, a default partition in use, and a month that can no longer be created. */
    private static void accountsOfTheOldVersions() throws SQLException {
        migrate("8");
        as("", st -> st.execute("SELECT astra_ledger_ensure_partition('2026-01-10')"));
        post("mig-a", "2026-01-31", "OLD-MONTH", "12.34");
        post("mig-b", "2019-05-02", "OLD-DEFAULT", "999999999999.99");
        migrate(BEFORE);

        post("mig-a", "2026-01-01", "MONTH", "0.0001");
        for (String tenant : TENANTS) {
            post(tenant, "2019-05-31", "DEFAULT", "73000");
            postInDollars(tenant, "2019-06-01", "DOLLARS");
        }
        post("mig-a", "0202-06-12", "LONG-AGO", "5");      // mistyped years, which nothing refused
        post("mig-b", "20261-02-24", "FAR-AHEAD", "6");

        // A month whose creator rolled back and that the kernel remembered all the same
        assertThrows(IllegalStateException.class, () -> as("mig-a", st -> {
            st.execute("SELECT astra_ledger_ensure_partition('2026-03-05')");
            throw new IllegalStateException("the document fails");
        }));
        post("mig-a", "2026-03-05", "ROLLED-BACK", "7");
        assertEquals(List.of("astra_ledger_default"), partitionsOf("mig-a", "ROLLED-BACK"));
        SQLException stuck = assertThrows(SQLException.class, () -> as("mig-a", st -> st.execute("SELECT astra_ledger_ensure_partition('2026-03-05')")));
        assertTrue(stuck.getMessage().contains("updated partition constraint for default partition"), stuck.getMessage());
    }

    @Test
    void everyEntryMovesToItsMonthUnchanged() throws SQLException {
        accountsOfTheOldVersions();
        Map<String, List<String>> before = entries();
        assertEquals(List.of(12, 8), before.values().stream().map(List::size).toList());

        migrate(AFTER);

        assertEquals(before, entries());
        assertEquals(List.of("astra_ledger_0202_06", "astra_ledger_2019_05", "astra_ledger_2019_06", "astra_ledger_20261_02", "astra_ledger_2026_01", "astra_ledger_2026_03"),
                partitions().stream().sorted().toList());
        assertEquals(List.of("astra_ledger_2019_05"), partitionsOf("mig-b", "OLD-DEFAULT"));
        assertEquals(List.of("astra_ledger_2019_06"), partitionsOf("mig-a", "DOLLARS"));
        assertEquals(List.of("astra_ledger_2026_01"), partitionsOf("mig-a", "OLD-MONTH"));
        assertEquals(List.of("astra_ledger_2026_03"), partitionsOf("mig-a", "ROLLED-BACK"));
        assertEquals(List.of("astra_ledger_0202_06"), partitionsOf("mig-a", "LONG-AGO"));
        assertEquals(List.of("astra_ledger_20261_02"), partitionsOf("mig-b", "FAR-AHEAD"));
        assertEquals(List.of("t"), catalog("SELECT to_regclass('astra_ledger_default') IS NULL"));
    }

    @Test
    void everyMonthIsProtectedAndTheNextEntryGetsANewId() throws SQLException {
        accountsOfTheOldVersions();
        migrate(AFTER);

        assertEquals("true true 1 3 astra_ledger_no_truncate,astra_ledger_no_update_delete", protection("astra_ledger"));
        for (String month : partitions()) {
            assertEquals("true true 1 3 astra_ledger_no_truncate,astra_ledger_no_update_delete", protection(month), month);
            for (String change : List.of("TRUNCATE " + month, "DELETE FROM " + month, "UPDATE " + month + " SET remarks = 'x'")) {
                // A month without rows of this tenant has nothing to delete, so each month is asked as a tenant that has some
                String owner = as("mig-a", st -> list(st, "SELECT 1 FROM " + month)).isEmpty() ? "mig-b" : "mig-a";
                SQLException refused = assertThrows(SQLException.class, () -> as(owner, st -> st.executeUpdate(change)), change);
                assertTrue(refused.getMessage().contains("append-only"), refused.getMessage());
            }
            assertEquals(List.of(), as("mig-c", st -> list(st, "SELECT id FROM " + month)), month);
        }
        String last = as("mig-a", st -> list(st, "SELECT max(id) FROM astra_ledger")).getFirst();
        post("mig-a", "2026-03-06", "NEXT", "1");
        assertEquals(List.of("t", "t"), as("mig-a", st -> list(st, "SELECT id > " + last + " FROM astra_ledger WHERE voucher_no = 'NEXT'")));
    }

    @Test
    void aLedgerWithNothingInItsDefaultPartitionOnlyLosesThatPartition() throws SQLException {
        migrate(BEFORE);
        as("", st -> st.execute("SELECT astra_ledger_ensure_partition('2026-01-10')"));
        post("mig-a", "2026-01-31", "MONTH", "12.34");
        Map<String, List<String>> before = entries();
        migrate(AFTER);
        assertEquals(before, entries());
        assertEquals(List.of("astra_ledger_2026_01"), partitions());
        SQLException noMonth = assertThrows(SQLException.class, () -> post("mig-a", "2026-02-01", "X", "1"));
        assertTrue(noMonth.getMessage().contains("no partition"), noMonth.getMessage());
    }

    @Test
    void whatWouldLoseAnEntryChangesNothing() throws SQLException {
        accountsOfTheOldVersions();
        // Swallows one row on its way to its month, as nothing in the ledger should
        as("", st -> st.execute("CREATE FUNCTION swallow() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN IF NEW.voucher_no = ''LONG-AGO'' AND NEW.debit > 0 THEN RETURN NULL; END IF; RETURN NEW; END';"
                + "CREATE TRIGGER swallow BEFORE INSERT ON astra_ledger FOR EACH ROW EXECUTE FUNCTION swallow()"));
        Map<String, List<String>> before = entries();
        List<String> tables = partitions();
        String parent = protection("astra_ledger");
        String rest = protection("astra_ledger_default");

        FlywayException refused = assertThrows(FlywayException.class, () -> migrate(AFTER));

        assertTrue(refused.getMessage().contains("is not the same after moving it"), refused.getMessage());
        assertEquals(before, entries());
        assertEquals(tables, partitions());
        assertEquals(parent, protection("astra_ledger"));
        assertEquals(rest, protection("astra_ledger_default"));
        assertFalse(parent.contains("no_truncate"), parent);

        as("", st -> st.execute("DROP TRIGGER swallow ON astra_ledger"));
        migrate(AFTER);
        assertEquals(before, entries());
    }

    /** The migration fails with these words, and the ledger is as it was. */
    private static void refused(String... words) throws SQLException {
        Map<String, List<String>> before = entries();
        List<String> tables = partitions();
        FlywayException refused = assertThrows(FlywayException.class, () -> migrate(AFTER));
        for (String word : words) assertTrue(refused.getMessage().contains(word), refused.getMessage());
        assertEquals(before, entries());
        assertEquals(tables, partitions());
        assertEquals("true true 1 3 astra_ledger_no_update_delete", protection("astra_ledger"));
        assertEquals("true true 1 3 astra_ledger_no_update_delete", protection("astra_ledger_default"));
    }

    @Test
    void aColumnTheMigrationDoesNotKnowStopsIt() throws SQLException {
        migrate(BEFORE);
        as("", st -> st.execute("ALTER TABLE astra_ledger ADD COLUMN cost_center text NOT NULL DEFAULT 'none'"));
        post("mig-a", "2019-05-02", "PLAIN", "1");
        as("mig-b", st -> st.executeUpdate("INSERT INTO astra_ledger (tenant_id, posting_date, account, debit, voucher_type, voucher_no, posted_by, cost_center) "
                + "VALUES ('mig-b', '2019-05-02', '131', 1, 'JournalEntry', 'EXTRA', 'u', 'HCM')"));
        refused("entry 3 of 2019-05-02 is not the same");
    }

    @Test
    void whatCannotBecomeAMonthIsNamed() throws SQLException {
        for (String day : List.of("infinity", "-infinity", "294276-12-05", "4714-11-25 BC")) {
            flyway(AFTER).clean();
            migrate(BEFORE);
            post("mig-a", day, "X", "1");
            refused("an entry dated " + day);
        }
        flyway(AFTER).clean();
        migrate(BEFORE);
        post("mig-a", "0044-03-15 BC", "X", "1");
        post("mig-b", "0044-03-15", "X", "1");
        refused("the month that starts on 0044-03-01 AD needs a table named astra_ledger_0044_03");

        flyway(AFTER).clean();
        migrate(BEFORE);
        as("", st -> st.execute("SELECT astra_ledger_ensure_partition('2026-01-10')"));
        as("", st -> st.execute("ALTER TABLE astra_ledger DETACH PARTITION astra_ledger_2026_01"));
        post("mig-a", "2026-01-10", "X", "1");
        refused("the month that starts on 2026-01-01 AD needs a table named astra_ledger_2026_01");
    }

    @Test
    void moreMonthsThanPostgresCanLockNameTheSetting() throws SQLException {
        migrate(BEFORE);
        as("mig-a", st -> st.executeUpdate("INSERT INTO astra_ledger (tenant_id, posting_date, account, debit, voucher_type, voucher_no, posted_by) "
                + "SELECT 'mig-a', (date '1000-01-01' + make_interval(months => m))::date, '131', 1, 'X', 'X', 'u' FROM generate_series(1, 3000) m"));
        refused("Raise max_locks_per_transaction, now 64");
    }

    /** Waits until this many sessions queue for the ledger. */
    private static void awaitQueue(int sessions) throws Exception {
        for (int i = 0; i < 400; i++) {
            if (catalog("SELECT count(*) FROM pg_locks WHERE relation = 'astra_ledger'::regclass AND NOT granted").equals(List.of("" + sessions))) return;
            Thread.sleep(50);
        }
        throw new AssertionError("there are not " + sessions + " sessions waiting for the ledger");
    }

    /** An old pod is inside the old function, past its check, while the migration is ahead of it in the queue. */
    @Test
    void aMonthThatAnOldPodFinishesAfterTheMigrationIsProtectedLater() throws Exception {
        migrate(BEFORE);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch reading = new CountDownLatch(1);
            CountDownLatch bothWait = new CountDownLatch(1);
            Future<?> reader = threads.submit(() -> as("mig-b", st -> {
                list(st, "SELECT id FROM astra_ledger");
                reading.countDown();
                try {
                    return bothWait.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }));
            assertTrue(reading.await(30, TimeUnit.SECONDS));
            Future<?> migration = threads.submit(() -> migrate(AFTER));
            awaitQueue(1);
            Future<?> oldPod = threads.submit(() -> as("mig-a", st -> st.execute("SELECT astra_ledger_ensure_partition('2026-04-05')")));
            awaitQueue(2);
            bothWait.countDown();
            for (Future<?> f : List.of(reader, migration, oldPod)) f.get(60, TimeUnit.SECONDS);
        }
        assertEquals("true true 1 3 astra_ledger_no_update_delete", protection("astra_ledger_2026_04"));
        for (String tenant : TENANTS) post(tenant, "2026-04-05", "APRIL", "1");

        LedgerPartitions.protectMonths(flyway(AFTER).getConfiguration().getDataSource());

        assertEquals("true true 1 3 astra_ledger_no_truncate,astra_ledger_no_update_delete", protection("astra_ledger_2026_04"));
        SQLException truncate = assertThrows(SQLException.class, () -> as("mig-a", st -> st.executeUpdate("TRUNCATE astra_ledger_2026_04")));
        assertTrue(truncate.getMessage().contains("append-only"), truncate.getMessage());
        assertEquals(List.of(2, 2), entries().values().stream().map(List::size).toList());
    }
}
