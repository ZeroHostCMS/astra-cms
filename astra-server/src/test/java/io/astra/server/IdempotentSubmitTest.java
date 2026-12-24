package io.astra.server;

import io.astra.doctype.jobs.TenantJobRunner;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.IdempotencyStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.astra.server.SaleTestApp.SaleHook.ON_SUBMIT;
import static io.astra.server.SaleTestApp.SaleHook.runs;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Creating and submitting in one request, and repeating a create request without doing its work twice. */
@QuarkusTest
class IdempotentSubmitTest {

    private static final String URL = "/api/doc/TestSale";
    private static final String KEY = "Idempotency-Key";
    private static final String REPLAY = "Idempotent-Replay";
    private static final String ME = "u-me";
    private static final String OTHER = "u-other";

    @Inject DocumentStore store;
    @Inject IdempotencyStore keys;
    @Inject TenantTransactions tx;
    @Inject TenantJobRunner jobs;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private static String sale(String receipt) {
        return "{\"receipt\":\"" + receipt + "\",\"title\":\"Tea\",\"amount\":5}";
    }

    private static Response sell(String tenant, String key, String body) {
        return in(tenant).header(KEY, key).body(body).post(URL + "?submit=true");
    }

    private boolean exists(String tenant, String doctype, String name) {
        return TenantContext.call(tenant, () -> store.get(doctype, name)).isPresent();
    }

    private int keyCount(String tenant) {
        return TenantContext.call(tenant, () -> tx.inTenantTx(conn -> {
            try (var rs = conn.createStatement().executeQuery("SELECT count(*) FROM astra_idempotency")) {
                rs.next();
                return rs.getInt(1);
            }
        }));
    }

    /** A sale that somebody else made with a key. */
    private void theirs(String tenant, String key, String receipt) {
        TenantContext.run(tenant, () -> store.create("TestSale", Map.of("receipt", receipt), OTHER, null, false, key, d -> true));
    }

    /** Waits until a statement of the test database waits for a lock that another transaction holds. */
    private void awaitBlocked(String tenant) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            boolean waiting = TenantContext.call(tenant, () -> tx.inTenantTx(conn -> {
                try (var rs = conn.createStatement().executeQuery("SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted)")) {
                    rs.next();
                    return rs.getBoolean(1);
                }
            }));
            if (waiting) return;
            Thread.sleep(50);
        }
        throw new AssertionError("nothing waits for a lock");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-a/admin")
    void oneRequestDoesWhatTwoRequestsDo() {
        Response one = in("is-a").body(sale("R1")).post(URL + "?submit=true");
        one.then().statusCode(201).header("Location", matchesPattern(".*/api/doc/TestSale/R1")).header("X-Tx-LSN", notNullValue())
                .header(REPLAY, nullValue());
        in("is-a").body(sale("R2")).post(URL).then().statusCode(201).body("docstatus", equalTo(0)).body("version", equalTo(1));
        Response two = in("is-a").post(URL + "/R2/submit");
        two.then().statusCode(200);
        for (String field : List.of("doctype", "docstatus", "owner", "version", "data.stamp", "data.title", "data.amount")) {
            assertEquals(two.<Object>path(field), one.<Object>path(field), field);
        }
        one.then().body("docstatus", equalTo(1)).body("version", equalTo(2)).body("data.stamp", equalTo("submitted"));
        assertEquals(one.<Object>path("createdAt"), one.<Object>path("modifiedAt"));   // one transaction, one time
        for (String hook : List.of("beforeSave", "afterSave", "onSubmit")) assertEquals(runs(hook, "R2"), runs(hook, "R1"), hook);
        assertTrue(exists("is-a", "TestParcelCode", "R1"));
        in("is-a").get(URL + "/R1").then().body("", equalTo(one.jsonPath().getMap("")));
        in("is-a").queryParam("amount__gte", 5).queryParam("docstatus", 1).get(URL).then().body("size()", equalTo(2));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-b/clerk")
    void aSeriesGivesItsNextNumber() {
        assertEquals("ERR-00001", in("is-b").body("{\"title\":\"x\"}").post("/api/doc/TestErrand").path("name"));
        in("is-b").header(KEY, "k").body("{\"title\":\"x\"}").post("/api/doc/TestErrand?submit=true").then().statusCode(201)
                .body("name", equalTo("ERR-00002")).body("docstatus", equalTo(1));
        in("is-b").header(KEY, "k").body("{\"title\":\"x\"}").post("/api/doc/TestErrand?submit=true").then().statusCode(200)
                .body("name", equalTo("ERR-00002"));
        assertEquals("ERR-00003", in("is-b").body("{\"title\":\"x\"}").post("/api/doc/TestErrand").path("name"));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-c/admin")
    void theSubmitParameterIsTrueOrFalse() {
        in("is-c").body(sale("R1")).post(URL + "?submit=false").then().statusCode(201).body("docstatus", equalTo(0));
        for (String wrong : List.of("1", "yes", "TRUE")) {
            in("is-c").body(sale("R2")).post(URL + "?submit=" + wrong).then().statusCode(422).body("details[0].code", equalTo("doc.submit.parameter"));
        }
        assertFalse(exists("is-c", "TestSale", "R2"));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-d/admin")
    void aFailingSubmitLeavesNeitherTheDocumentNorTheKey() {
        ON_SUBMIT.put("D1", () -> { throw new DocValidationException("no stock"); });
        sell("is-d", "k1", sale("D1")).then().statusCode(422).body("errors[0]", equalTo("no stock"));
        assertFalse(exists("is-d", "TestSale", "D1"));
        assertFalse(exists("is-d", "TestParcelCode", "D1"));
        assertEquals(0, keyCount("is-d"));
        ON_SUBMIT.remove("D1");
        sell("is-d", "k1", "{\"receipt\":\"D1\",\"title\":\"Corrected\"}").then().statusCode(201).header(REPLAY, nullValue());
        sell("is-d", "k2", sale("D1")).then().statusCode(422).body("details[0].code", equalTo("doc.already-exists"));
        assertEquals(1, keyCount("is-d"));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-e/cashier")
    void parallelRequestsWithOneKeyCreateOneDocument() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Response>> answers = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            for (int i = 0; i < 20; i++) {
                answers.add(pool.submit(() -> {
                    await(start);
                    return sell("is-e", "E1", sale("E1"));
                }));
            }
            start.countDown();
            int created = 0;
            for (Future<Response> f : answers) {
                Response r = f.get();
                if (r.statusCode() == 201) created++;
                else r.then().statusCode(200).header(REPLAY, equalTo("true"));
                r.then().body("name", equalTo("E1")).body("docstatus", equalTo(1)).body("version", equalTo(2));
            }
            assertEquals(1, created);
        }
        for (String hook : List.of("beforeSave", "afterSave", "onSubmit")) assertEquals(1, runs(hook, "E1"), hook);
        assertEquals(1, keyCount("is-e"));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-f/admin")
    void aWaitingRequestDoesTheWorkWhenTheFirstFails() throws Exception {
        CountDownLatch inHook = new CountDownLatch(1);
        CountDownLatch fail = new CountDownLatch(1);
        ON_SUBMIT.put("F1", () -> {
            if (runs("onSubmit", "F1") > 1) return;
            inHook.countDown();
            await(fail);
            throw new DocValidationException("lost");
        });
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Response> first = pool.submit(() -> sell("is-f", "F1", sale("F1")));
            await(inHook);
            Future<Response> second = pool.submit(() -> sell("is-f", "F1", sale("F1")));
            awaitBlocked("is-f");
            assertEquals(1, runs("beforeSave", "F1"));   // the second waits for the key before any hook
            fail.countDown();
            first.get().then().statusCode(422);
            second.get().then().statusCode(201).header(REPLAY, nullValue()).body("docstatus", equalTo(1));
        } finally {
            fail.countDown();
        }
        sell("is-f", "F1", sale("F1")).then().statusCode(200).header(REPLAY, equalTo("true"));
    }

    @Test
    @TestSecurity(user = ME, roles = {"/tenants/is-g/admin", "/tenants/is-h/admin"})
    void aKeyBelongsToOneTenantAndOneDocType() {
        for (String tenant : List.of("is-g", "is-h")) {
            sell(tenant, "k", "{\"receipt\":\"G1\",\"title\":\"" + tenant + "\"}").then().statusCode(201).body("data.title", equalTo(tenant));
        }
        in("is-g").header(KEY, "k").body("{\"title\":\"x\"}").post("/api/doc/TestPayout").then().statusCode(201);
        in("is-g").post(URL + "/G1/cancel").then().statusCode(200);
        in("is-h").get(URL + "/G1").then().body("docstatus", equalTo(1));
        assertEquals(2, keyCount("is-g"));
        assertEquals(1, keyCount("is-h"));
    }

    @Test
    @TestSecurity(user = ME, roles = {"/tenants/is-i/robot", "/tenants/is-j/reader"})
    void aCallerWithoutReadOrCreatePermissionLearnsNothingFromAKey() {
        theirs("is-i", "used", "I1");
        String used = sell("is-i", "used", "{\"receipt\":\"I1\"}").then().statusCode(403).body("code", equalTo("permission.read")).extract().asString();
        assertEquals(used, sell("is-i", "unused", sale("I2")).then().statusCode(403).extract().asString());
        assertFalse(exists("is-i", "TestSale", "I2"));
        in("is-i").body(sale("I3")).post(URL + "?submit=true").then().statusCode(201);   // without a key as before

        theirs("is-j", "used", "J1");
        for (String key : List.of("used", "unused", "not valid")) {
            sell("is-j", key, sale("J1")).then().statusCode(403).body("code", equalTo("permission.create"));
        }
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-k/cashier")
    void aKeyOfAnotherPersonsDocumentIsNotFoundWhateverTheRequest() {
        theirs("is-k", "till-1", "SECRET-RECEIPT");
        Response same = in("is-k").header(KEY, "till-1").body("{\"receipt\":\"SECRET-RECEIPT\"}").post(URL);
        Response different = sell("is-k", "till-1", sale("K2"));
        same.then().statusCode(404).body("code", equalTo("doc.not-found")).header(REPLAY, nullValue());
        assertEquals(404, different.statusCode());
        assertEquals(same.asString(), different.asString());
        assertEquals(in("is-k").get(URL + "/till-1").asString(), same.asString());
        assertFalse(same.asString().contains("SECRET"));
        assertFalse(exists("is-k", "TestSale", "K2"));
    }

    @Test
    @TestSecurity(user = ME, roles = {"/tenants/is-l/admin"})
    void theSameKeyWithAnotherRequestIsAConflict() {
        String body = "{\"receipt\":\"L1\",\"title\":\"Tea\",\"amount\":5,\"details\":{\"a\":1,\"b\":[1,2]}}";
        sell("is-l", "k", body).then().statusCode(201);
        for (String same : List.of(
                "{\"details\":{\"b\":[1.0,2],\"a\":1},\"amount\":5.0,\"title\":\"Tea\",\"receipt\":\"L1\"}",
                "{ \"receipt\": \"L1\", \"title\": \"\\u0054ea\", \"amount\": 0.5e1, \"details\": { \"a\": 1, \"b\": [1, 2] } }")) {
            sell("is-l", "k", same).then().statusCode(200).header(REPLAY, equalTo("true")).body("name", equalTo("L1"));
        }
        for (String other : List.of(
                body.replace("5", "6"), body.replace("5", "\"5\""), body.replace("[1,2]", "[2,1]"), body.replace("Tea", "tea"),
                body.replace("\"title\":\"Tea\",", ""), body.replace("\"a\":1", "\"a\":1,\"c\":null"), body.replace("L1", "L2"),
                body.replace("5", "1e400"))) {
            sell("is-l", "k", other).then().statusCode(409).body("code", equalTo("doc.idempotency.conflict")).header(REPLAY, nullValue());
        }
        in("is-l").header(KEY, "k").body(body).post(URL).then().statusCode(409);
        in("is-l").header(KEY, "k").header("Content-Language", "en").body(body).post(URL + "?submit=true").then().statusCode(409);
        in("is-l").header(KEY, "draft").body(sale("L3")).post(URL).then().statusCode(201).body("docstatus", equalTo(0));
        in("is-l").header(KEY, "draft").body(sale("L3")).post(URL + "?submit=false").then().statusCode(200);
        sell("is-l", "draft", sale("L3")).then().statusCode(409);
        in("is-l").get(URL + "/L3").then().body("docstatus", equalTo(0));
        assertFalse(exists("is-l", "TestSale", "L2"));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-m/admin")
    void aReplayShowsTheDocumentAsItIsNowAndRunsNothing() {
        String body = "{\"receipt\":\"M1\",\"title\":\"Tea\",\"phone\":\"0901234567\"}";
        sell("is-m", "k", body).then().statusCode(201);
        in("is-m").post(URL + "/M1/cancel").then().statusCode(200);
        in("is-m").post(URL + "/M1/amend").then().statusCode(201).body("name", equalTo("M1-1"));
        int saves = runs("beforeSave", "M1");
        String now = in("is-m").get(URL + "/M1").asString();
        for (int i = 0; i < 2; i++) {
            Response replay = sell("is-m", "k", body);
            replay.then().statusCode(200).header(REPLAY, equalTo("true")).header("X-Tx-LSN", notNullValue()).body("docstatus", equalTo(2));
            assertEquals(now, replay.asString());   // the same fields, shown the same way, as reading it
        }
        assertEquals(now, in("is-m").get(URL + "/M1").asString());
        assertEquals(1, runs("onSubmit", "M1"));
        assertEquals(saves, runs("beforeSave", "M1"));
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-n/admin")
    void aKeyIsShortPrintableAndAlone() {
        for (String wrong : List.of("", " ", "two words", "a,b", "khoá", "x".repeat(201))) {
            sell("is-n", wrong, sale("N1")).then().statusCode(422).body("details[0].code", equalTo("doc.idempotency.key-invalid"));
        }
        in("is-n").header(KEY, "a", "b").body(sale("N1")).post(URL).then().statusCode(422)
                .body("details[0].code", equalTo("doc.idempotency.key-repeated"));
        in("is-n").header(KEY, "a", "a").body(sale("N1")).post(URL).then().statusCode(422);
        assertFalse(exists("is-n", "TestSale", "N1"));
        sell("is-n", "x".repeat(200), sale("N1")).then().statusCode(201);
        sell("is-n", "\"0194-~!\"", sale("N2")).then().statusCode(201);
    }

    @Test
    @TestSecurity(user = ME, roles = {"/tenants/is-o/admin", "/tenants/is-p/clerk"})
    void submittingInTheSameRequestNeedsTheSamePermission() {
        in("is-o").header(KEY, "k").body("{\"title\":\"x\"}").post("/api/doc/TestPayout?submit=true").then().statusCode(403)
                .body("code", equalTo("permission.segregation-of-duties"));
        in("is-o").get("/api/doc/TestPayout").then().body("size()", equalTo(0));
        assertEquals(0, keyCount("is-o"));
        in("is-o").header(KEY, "k").body("{\"title\":\"x\"}").post("/api/doc/TestPayout").then().statusCode(201)
                .body("name", equalTo("PAY-00001"));

        sell("is-p", "k", sale("P1")).then().statusCode(403).body("code", equalTo("permission.submit"));
        assertEquals(0, runs("beforeSave", "P1"));
        in("is-p").header(KEY, "k").body(sale("P1")).post(URL).then().statusCode(201);
    }

    @Test
    @TestSecurity(user = ME, roles = "/tenants/is-q/admin")
    void whatCannotBeSubmittedAtOnceSaysSo() {
        ExpressFixtures.tenant(store, "is-q");
        String order = "{\"customer\":\"C001\",\"receiver_name\":\"Lan\",\"receiver_phone\":\"0901234567\",\"receiver_address\":\"1 Le Loi\",\"weight_kg\":1}";
        in("is-q").header(KEY, "k").body(order).post("/api/doc/CustomerOrder?submit=true").then().statusCode(422)
                .body("details[0].code", equalTo("doc.submit.global-transaction"));
        String name = in("is-q").header(KEY, "k").body(order).post("/api/doc/CustomerOrder").then().statusCode(201).body("docstatus", equalTo(0)).extract().path("name");
        in("is-q").header(KEY, "k").body(order).post("/api/doc/CustomerOrder").then().statusCode(200).body("name", equalTo(name));
        in("is-q").body("{\"code\":\"X\"}").post("/api/doc/TestParcelCode?submit=true").then().statusCode(422)
                .body("details[0].code", equalTo("doctype.not-submittable"));
        assertFalse(exists("is-q", "TestParcelCode", "X"));
        TenantContext.run("is-q", () -> assertEquals("doctype.child.no-documents", assertThrows(DocValidationException.class,
                () -> store.create("TestSheetLine", Map.of("qty", 1), ME, null, true, null, d -> true)).localized().code()));
    }

    // ---- keys at rest

    /** Claiming a key reads the row of a transaction it has just waited for, which only this level shows. */
    @Test
    void transactionsReadWhatOthersHaveCommitted() {
        assertEquals("read committed", TenantContext.call("is-r", () -> tx.inTenantTx(conn -> {
            try (var rs = conn.createStatement().executeQuery("SHOW transaction_isolation")) {
                rs.next();
                return rs.getString(1);
            }
        })));
    }

    private void agedKeys(String tenant, int count, int days) {
        TenantContext.run(tenant, () -> tx.inTenantTx(conn -> {
            try (var ps = conn.prepareStatement("INSERT INTO astra_idempotency (tenant_id, doctype, key, request_hash, document_name, created_at) "
                    + "SELECT ?, 'TestSale', ? || '-' || i, '\\x00', 'x', now() - make_interval(days => ?) FROM generate_series(1, ?) i")) {
                ps.setString(1, tenant);
                ps.setInt(3, days);
                ps.setString(2, "d" + days);
                ps.setInt(4, count);
                return ps.executeUpdate();
            }
        }));
    }

    @Test
    void expiredKeysAreDeletedInBatchesPerTenant() {
        agedKeys("is-s", 25, 91);
        agedKeys("is-s", 3, 89);
        agedKeys("is-t", 4, 91);
        List<Integer> batches = TenantContext.call("is-s", () -> List.of(keys.deleteExpired(10), keys.deleteExpired(10), keys.deleteExpired(10), keys.deleteExpired(10)));
        assertEquals(List.of(10, 10, 5, 0), batches);
        assertEquals(3, keyCount("is-s"));
        assertEquals(4, keyCount("is-t"));
        jobs.runFor("is-t");
        assertEquals(0, keyCount("is-t"));
    }

    @Test
    void keysAreIsolatedByTenantAndTheCleanupHasAnIndex() {
        agedKeys("is-u", 1, 0);
        assertEquals(0, keyCount("is-other"));
        assertThrows(IllegalStateException.class, () -> TenantContext.run("is-other", () -> tx.inTenantTx(conn -> conn.createStatement()
                .executeUpdate("INSERT INTO astra_idempotency (tenant_id, doctype, key, request_hash) VALUES ('is-u', 'TestSale', 'forged', '\\x00')"))));
        String plan = TenantContext.call("is-u", () -> tx.inTenantTx(conn -> {
            StringBuilder lines = new StringBuilder();
            try (var st = conn.createStatement()) {
                st.execute("SET LOCAL enable_seqscan = off");   // the test table is too small for the planner to bother
                try (var rs = st.executeQuery("EXPLAIN DELETE FROM astra_idempotency WHERE ctid = ANY (ARRAY(SELECT ctid FROM astra_idempotency "
                        + "WHERE created_at < now() - make_interval(days => 90) ORDER BY created_at LIMIT 10 FOR UPDATE SKIP LOCKED))")) {
                    while (rs.next()) lines.append(rs.getString(1)).append('\n');
                }
            }
            return lines.toString();
        }));
        assertTrue(plan.contains("Index Scan using astra_idempotency_age_idx") && plan.contains("created_at < "), plan);
    }

    // ---- locks

    private <T> T locked(String tenant, String name, LockMode mode, Callable<T> then) {
        return TenantContext.call(tenant, () -> tx.inTenantTx(conn -> {
            store.lock("TestSale", name, mode);
            return then.call();
        }));
    }

    @Test
    void sharedLocksGoTogetherAndAnExclusiveOneWaitsForThem() throws Exception {
        TenantContext.run("is-v", () -> store.insert("TestSale", Map.of("receipt", "V1", "title", "before"), ME));
        CountDownLatch bothHold = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            try {
                Callable<Boolean> shared = () -> locked("is-v", "V1", LockMode.SHARED, () -> {
                    bothHold.countDown();
                    await(release);
                    return true;
                });
                Future<Boolean> one = pool.submit(shared);
                Future<Boolean> two = pool.submit(shared);
                await(bothHold);   // each reached this with the other still holding
                Future<Long> exclusive = pool.submit(() -> locked("is-v", "V1", LockMode.EXCLUSIVE, release::getCount));
                awaitBlocked("is-v");
                assertFalse(exclusive.isDone());
                assertEquals("before", TenantContext.call("is-v", () -> store.get("TestSale", "V1")).orElseThrow().get("title"));   // reads do not wait
                release.countDown();
                assertTrue(one.get() && two.get());
                assertEquals(0L, exclusive.get());   // it got the lock only after they were let go
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void whoWaitedForAnExclusiveLockReadsWhatItsHolderWrote() throws Exception {
        TenantContext.run("is-w", () -> store.insert("TestSale", Map.of("receipt", "W1", "title", "before"), ME));
        CountDownLatch holds = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            try {
                Future<?> writer = pool.submit(() -> locked("is-w", "W1", LockMode.EXCLUSIVE, () -> {
                    store.update("TestSale", "W1", Map.of("title", "after"));
                    holds.countDown();
                    await(release);
                    return null;
                }));
                await(holds);
                Future<Document> reader = pool.submit(() -> locked("is-w", "W1", LockMode.SHARED, () -> store.get("TestSale", "W1").orElseThrow()));
                awaitBlocked("is-w");
                release.countDown();
                writer.get();
                assertEquals("after", reader.get().get("title"));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void aLockNeedsATransactionAndADocumentOfThisTenant() {
        TenantContext.run("is-x", () -> {
            store.insert("TestSale", Map.of("receipt", "X1"), ME);
            assertThrows(IllegalStateException.class, () -> store.lock("TestSale", "X1", LockMode.SHARED));
            store.insert("Customer", Map.of("code", "C1", "customer_name", "An"), ME);
            String parcel = store.insert("TestParcel", Map.of("customer", "C1"), ME).name();   // stored by month, looked up by date
            tx.inTenantTx(conn -> {
                store.lock("TestParcel", parcel, LockMode.EXCLUSIVE);
                return null;
            });
        });
        for (LockMode mode : LockMode.values()) {
            DocValidationException missing = assertThrows(DocValidationException.class, () -> locked("is-y", "X1", mode, () -> null));
            assertEquals("doc.not-found", missing.localized().code());
        }
    }
}
