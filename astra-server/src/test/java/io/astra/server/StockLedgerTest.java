package io.astra.server;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.stock.StockLedgerStore;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.i18n.Message;
import io.astra.spi.stock.StockLedger;
import io.astra.spi.stock.StockLedger.Balance;
import io.astra.spi.stock.StockLedger.Kind;
import io.astra.spi.stock.StockLedger.Movement;
import io.astra.spi.stock.StockLedger.Posted;
import io.astra.spi.tenant.TenantContext;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The stock ledger: moving-average cost worked out by hand, reversals, concurrency, isolation and who may read it. */
@QuarkusTest
class StockLedgerTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);

    @Inject DocumentStore store;
    @Inject StockLedger stock;
    @Inject StockLedgerStore ledger;
    @Inject TenantTransactions tx;
    @Inject AgroalDataSource dataSource;

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    /** Milk and beans in litres and kilograms, a latte that is not stocked, and two warehouses. */
    private void cafe(String tenant) {
        TenantContext.run(tenant, () -> {
            for (String unit : List.of("L", "ML", "KG", "CUP")) store.insert("UoM", Map.of("code", unit, "title", unit), "fixture");
            store.insert("ItemGroup", Map.of("code", "G", "title", "Group"), "fixture");
            item("MILK", "L", true);
            item("BEANS", "KG", true);
            item("LATTE", "CUP", false);
            for (String warehouse : List.of("W1", "W2")) store.insert("Warehouse", Map.of("code", warehouse, "title", warehouse), "fixture");
        });
    }

    private void item(String code, String unit, boolean stocked) {
        store.insert("Item", Map.of("code", code, "title", code, "group", "G", "stock_unit", unit, "stocked", stocked), "fixture");
    }

    private static BigDecimal n(String number) { return new BigDecimal(number); }

    private static Movement in(String qty, String rate) { return Movement.received("1", "MILK", "W1", n(qty), "L", n(rate)); }

    private static Movement out(String qty) { return Movement.issued("1", "MILK", "W1", n(qty), "L"); }

    private List<Posted> post(String voucher, Movement... movements) { return stock.post("Test", voucher, DAY, List.of(movements)); }

    /** {@code kind qty rate value}, one per row, every digit as it is stored. */
    private static List<String> shown(List<Posted> rows) {
        return rows.stream().map(p -> p.kind() + " " + p.qty().toPlainString() + " " + (p.rate() == null ? "-" : p.rate().toPlainString()) + " " + p.value().toPlainString()).toList();
    }

    private void assertBalance(String qty, String value, String lastRate) { assertBalance("MILK", "W1", qty, value, lastRate); }

    private void assertBalance(String item, String warehouse, String qty, String value, String lastRate) {
        Balance b = stock.balance(item, warehouse);
        assertEquals(qty + " " + value + " " + lastRate, b.qty().toPlainString() + " " + b.value().toPlainString() + " " + (b.lastRate() == null ? "-" : b.lastRate().toPlainString()));
    }

    /** The balances are what the ledger adds up to, and computing them again changes nothing. */
    private void assertLedgerAddsUp(String tenant) {
        TenantContext.run(tenant, () -> {
            List<Map<String, Object>> stored = ledger.balanceRows(null, null);
            assertFalse(stored.isEmpty());
            assertEquals(stored.size(), ledger.rebuildBalances());
            assertEquals(stored, ledger.balanceRows(null, null));
        });
    }

    private static String refusal(Runnable work) {
        return assertThrows(DocValidationException.class, work::run).messages().getFirst().code();
    }

    /** What a piece of work returned, or the code it was refused with. */
    private static String outcome(String tenant, Callable<String> work) {
        return TenantContext.call(tenant, () -> {
            try {
                return work.call();
            } catch (DocValidationException refused) {
                return refused.messages().getFirst().code();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** Sixteen at a time: every waiting transaction holds a connection, and more of them would test the pool of 20, not the ledger. */
    private static List<String> atOnce(String tenant, List<Callable<String>> work) throws Exception {
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch go = new CountDownLatch(1);
            Semaphore connections = new Semaphore(16);
            List<Future<String>> running = new ArrayList<>();
            for (Callable<String> w : work) {
                running.add(threads.submit(() -> {
                    go.await();
                    connections.acquire();
                    try {
                        return outcome(tenant, w);
                    } finally {
                        connections.release();
                    }
                }));
            }
            go.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> f : running) outcomes.add(f.get(60, TimeUnit.SECONDS));
            return outcomes;
        }
    }

    /** Runs {@code second} while {@code first} has done its work and not committed yet. */
    private List<String> overlapping(String tenant, Callable<String> first, Callable<String> second) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        return atOnce(tenant, List.of(
                () -> tx.inTenantTx(conn -> {
                    try {
                        return first.call();
                    } finally {
                        done.countDown();
                        Thread.sleep(500);
                    }
                }),
                () -> {
                    done.await();
                    return second.call();
                }));
    }

    // --- Cost ---

    @Test
    void costsFollowTheMovingAverageThroughAShortageAndBack() {
        cafe("stk-cost");
        TenantContext.run("stk-cost", () -> {
            assertEquals(List.of("MOVEMENT 10.000000 30000.000000 300000.0000"), shown(post("V1", in("10", "30000"))));
            assertEquals(List.of("MOVEMENT 5.000000 33000.500000 165002.5000"), shown(post("V2", in("5", "33000.5"))));
            assertBalance("15.000000", "465002.5000", "33000.500000");
            // 465002.5 × 4 ÷ 15 = 124000.6666…
            assertEquals(List.of("MOVEMENT -4.000000 31000.166675 -124000.6667"), shown(post("V3", out("4"))));
            assertBalance("11.000000", "341001.8333", "33000.500000");
            // The 11 left cost all their 341001.8333, the 2 that are missing cost the last known 33000.5 each
            assertEquals(List.of("MOVEMENT -13.000000 31307.910254 -407002.8333"), shown(post("V4", out("13"))));
            assertBalance("-2.000000", "-66001.0000", "33000.500000");
            assertEquals(List.of("MOVEMENT -0.500000 33000.500000 -16500.2500"), shown(post("V5", out("0.5"))));
            assertBalance("-2.500000", "-82501.2500", "33000.500000");
            // 1 of the 2.5 is settled: it was taken for 33000.5 and cost 36000
            assertEquals(List.of("MOVEMENT 1.000000 36000.000000 36000.0000", "REVALUATION 0.000000 - -2999.5000"), shown(post("V6", in("1", "36000"))));
            assertBalance("-1.500000", "-49500.7500", "36000.000000");
            // The other 1.5 were taken for 33000.5 and cost 35000; the 2.5 left over are worth 35000 each
            assertEquals(List.of("MOVEMENT 4.000000 35000.000000 140000.0000", "REVALUATION 0.000000 - -2999.2500"), shown(post("V7", in("4", "35000"))));
            assertBalance("2.500000", "87500.0000", "35000.000000");
            assertEquals(List.of("MOVEMENT -2.500000 35000.000000 -87500.0000"), shown(post("V8", out("2.5"))));
            assertBalance("0.000000", "0.0000", "35000.000000");
        });
        assertLedgerAddsUp("stk-cost");
    }

    @Test
    void whatWasNeverReceivedCostsNothingUntilItIs() {
        cafe("stk-norate");
        TenantContext.run("stk-norate", () -> {
            assertEquals(List.of("MOVEMENT -3.000000 0.000000 0.0000"), shown(post("V1", out("3"))));
            assertBalance("-3.000000", "0.0000", "-");
            // 500 paid for 5: the 3 already gone cost 300 of it, the 2 left are worth 200
            assertEquals(List.of("MOVEMENT 5.000000 100.000000 500.0000", "REVALUATION 0.000000 - -300.0000"), shown(post("V2", in("5", "100"))));
            assertBalance("2.000000", "200.0000", "100.000000");
        });
        assertLedgerAddsUp("stk-norate");
    }

    @Test
    void roundingLeavesNothingBehind() {
        cafe("stk-round");
        TenantContext.run("stk-round", () -> {
            assertEquals(List.of("MOVEMENT 3.000000 3.333333 10.0000"), shown(post("V1", Movement.receivedFor("1", "MILK", "W1", n("3"), "L", n("10")))));
            assertEquals("-3.3333", post("V2", out("1")).getFirst().value().toPlainString());
            assertEquals("-3.3334", post("V3", out("1")).getFirst().value().toPlainString());   // 6.6667 ÷ 2 = 3.33335
            assertEquals("-3.3333", post("V4", out("1")).getFirst().value().toPlainString());   // the last one takes what is left
            assertBalance("0.000000", "0.0000", "3.333333");
        });
    }

    @Test
    void aTransferMovesTheExactValue() {
        cafe("stk-transfer");
        TenantContext.run("stk-transfer", () -> {
            post("V1", Movement.receivedFor("1", "MILK", "W1", n("3000000"), "L", n("10000000")));
            post("V2", Movement.issued("1", "MILK", "W2", n("1"), "L"));   // W2 is short of one litre, at no known rate
            // 10000000 × 1000000 ÷ 3000000; at the rounded rate of 3.333333 it would be 3333333.0000
            List<Posted> moved = post("V3", Movement.issued("out", "MILK", "W1", n("1000000"), "L"), Movement.transferred("in", "MILK", "W2", n("1000000"), "L", "out"));
            assertEquals(List.of("MOVEMENT -1000000.000000 3.333333 -3333333.3333", "MOVEMENT 1000000.000000 3.333333 3333333.3333", "REVALUATION 0.000000 - -3.3333"), shown(moved));
            assertBalance("MILK", "W1", "2000000.000000", "6666666.6667", "3.333333");
            assertBalance("MILK", "W2", "999999.000000", "3333330.0000", "3.333333");

            assertEquals("stock.transfer.source", refusal(() -> post("V4", Movement.transferred("in", "MILK", "W2", n("1"), "L", "out"))));
            assertEquals("stock.transfer.source", refusal(() -> post("V4", Movement.issued("out", "MILK", "W1", n("2"), "L"), Movement.transferred("in", "MILK", "W2", n("1"), "L", "out"))));
            assertEquals("stock.transfer.source", refusal(() -> post("V4", Movement.issued("out", "MILK", "W1", n("1"), "L"),
                    Movement.transferred("a", "MILK", "W2", n("1"), "L", "out"), Movement.transferred("b", "MILK", "W2", n("1"), "L", "out"))));
            assertEquals("stock.transfer.source", refusal(() -> post("V4", Movement.issued("out", "MILK", "W1", n("1"), "L"), Movement.transferred("in", "BEANS", "W2", n("1"), "KG", "out"))));
        });
        assertLedgerAddsUp("stk-transfer");
    }

    @Test
    void anEarlierDateIsRecordedAndChangesNoCostBeforeIt() {
        cafe("stk-back");
        TenantContext.run("stk-back", () -> {
            post("V1", in("10", "100"));
            post("V2", out("5"));
            stock.post("Test", "V3", DAY.minusDays(10), List.of(in("5", "200")));   // (500 + 1000) ÷ 10 from now on
            assertEquals(List.of("MOVEMENT -1.000000 150.000000 -150.0000"), shown(post("V4", out("1"))));
            assertEquals(List.of("2026-12-24", "2026-12-14", "2026-12-24", "2026-12-24"), ledger.entries(null, "MILK", "W1", 10).stream().map(e -> e.get("posting_date")).toList());
            assertEquals("-500.0000", ledger.entries("V2", null, null, 10).getFirst().get("value").toString());
        });
    }

    // --- Reversal ---

    @Test
    void aVoucherTakenBackAtOnceLeavesWhatWasThere() {
        cafe("stk-undo");
        TenantContext.run("stk-undo", () -> {
            post("V1", in("5", "10"));
            post("V2", out("8"));   // 50 for the stock and 3 × 10
            assertBalance("-3.000000", "-30.0000", "10.000000");
            assertEquals(List.of("MOVEMENT 8.000000 12.000000 96.0000", "REVALUATION 0.000000 - -6.0000"), shown(post("V3", in("8", "12"))));
            assertBalance("5.000000", "60.0000", "12.000000");
            assertEquals(List.of("REVERSAL 0.000000 - 6.0000", "REVERSAL -8.000000 12.000000 -96.0000"), shown(stock.reverse("Test", "V3")));
            assertBalance("-3.000000", "-30.0000", "10.000000");   // the rate of the receipt that is gone is forgotten too
            assertEquals(List.of("REVERSAL 8.000000 10.000000 80.0000"), shown(stock.reverse("Test", "V2")));
            assertBalance("5.000000", "50.0000", "10.000000");

            // One item several times in one voucher, below zero and back
            Movement[] several = {Movement.issued("a", "MILK", "W1", n("7"), "L"), Movement.received("b", "MILK", "W1", n("3"), "L", n("17")), Movement.issued("c", "MILK", "W1", n("0.3"), "L")};
            post("V4", several);
            assertTrue(stock.reverse("Test", "V4").stream().allMatch(p -> p.kind() == Kind.REVERSAL));
            assertBalance("5.000000", "50.0000", "10.000000");
        });
        assertLedgerAddsUp("stk-undo");
    }

    @Test
    void takingBackAReceiptThatWasPartlySoldLeavesNoValueWithoutGoods() {
        cafe("stk-sold");
        TenantContext.run("stk-sold", () -> {
            // 10 at 100 and 10 at 200, then 10 sold at the average of 150: 10 left, worth 1500
            post("A", in("10", "100"));
            post("B", in("10", "200"));
            post("S", out("10"));
            assertEquals(List.of("REVERSAL -10.000000 100.000000 -1000.0000", "REVALUATION 0.000000 - -500.0000"), shown(stock.reverse("Test", "A")));
            assertBalance("0.000000", "0.0000", "200.000000");

            // The same on the other side: the dearer receipt goes, and 500 too much went with it
            post("C", Movement.received("1", "MILK", "W2", n("10"), "L", n("100")));
            post("D", Movement.received("1", "MILK", "W2", n("10"), "L", n("200")));
            post("T", Movement.issued("1", "MILK", "W2", n("10"), "L"));
            assertEquals(List.of("REVERSAL -10.000000 200.000000 -2000.0000", "REVALUATION 0.000000 - 500.0000"), shown(stock.reverse("Test", "D")));
            assertBalance("MILK", "W2", "0.000000", "0.0000", "100.000000");
        });
        assertLedgerAddsUp("stk-sold");
    }

    @Test
    void aReversalNeverLeavesQuantityAndValueOnOppositeSidesOfZero() {
        cafe("stk-sides");
        TenantContext.run("stk-sides", () -> {
            // 1 at 1000 and 19 at 1, then 10 sold for 509.5. Without the dear one 9 are left with -490.5: they are worth 1 each
            post("A", in("1", "1000"));
            post("B", in("19", "1"));
            post("S", out("10"));
            assertEquals(List.of("REVERSAL -1.000000 1000.000000 -1000.0000", "REVALUATION 0.000000 - 499.5000"), shown(stock.reverse("Test", "A")));
            assertBalance("9.000000", "9.0000", "1.000000");

            // 10 at 10 and 10 at 30, then 12 sold for 240. Without the cheap ones 2 are missing with +60: they are owed at 30 each
            post("C", Movement.received("1", "BEANS", "W1", n("10"), "KG", n("10")));
            post("D", Movement.received("1", "BEANS", "W1", n("10"), "KG", n("30")));
            post("T", Movement.issued("1", "BEANS", "W1", n("12"), "KG"));
            assertEquals(List.of("REVERSAL -10.000000 10.000000 -100.0000", "REVALUATION 0.000000 - -120.0000"), shown(stock.reverse("Test", "C")));
            assertBalance("BEANS", "W1", "-2.000000", "-60.0000", "30.000000");
        });
        assertLedgerAddsUp("stk-sides");
    }

    /** Whatever happens, the values handed to callers add up to the value in stock, so the inventory account can follow. */
    @Test
    void everyChangeOfValueIsReturnedToTheCaller() {
        cafe("stk-random");
        TenantContext.run("stk-random", () -> {
            Random random = new Random(20261224);
            BigDecimal[] returned = {BigDecimal.ZERO};
            List<String> open = new ArrayList<>();
            int revaluations = 0;
            for (int i = 0; i < 150; i++) {
                List<Posted> rows;
                if (!open.isEmpty() && random.nextInt(4) == 0) {
                    rows = stock.reverse("Test", open.remove(random.nextInt(open.size())));
                } else {
                    BigDecimal qty = BigDecimal.valueOf(random.nextInt(1, 9_000_000), 6);
                    String warehouse = random.nextBoolean() ? "W1" : "W2";
                    rows = post("R" + i, random.nextInt(5) < 2 ? Movement.received("1", "MILK", warehouse, qty, "L", BigDecimal.valueOf(random.nextInt(50_000_000), 3))
                            : Movement.issued("1", "MILK", warehouse, qty, "L"));
                    open.add("R" + i);
                }
                for (Posted p : rows) returned[0] = returned[0].add(p.value());
                revaluations += (int) rows.stream().filter(p -> p.kind() == Kind.REVALUATION).count();
                assertEquals(returned[0], stock.balance("MILK", "W1").value().add(stock.balance("MILK", "W2").value()), "after step " + i);
            }
            assertTrue(revaluations > 5, "only " + revaluations + " revaluations: the sequence tests little");
        });
        assertLedgerAddsUp("stk-random");
    }

    // --- Once only ---

    @Test
    void aVoucherPostsOnceAndIsReversedOnce() {
        cafe("stk-once");
        TenantContext.run("stk-once", () -> {
            post("V1", in("10", "100"));
            assertEquals("stock.voucher.already-posted", refusal(() -> post("V1", in("10", "100"))));
            assertEquals("stock.voucher.already-posted", refusal(() -> stock.post("Test", "V1", DAY.minusMonths(1), List.of(Movement.received("2", "BEANS", "W1", n("1"), "KG", n("1"))))));
            assertBalance("10.000000", "1000.0000", "100.000000");
            stock.post("Other", "V1", DAY, List.of(in("1", "100")));   // another voucher type numbers its own
            assertEquals(1, stock.reverse("Test", "V1").size());
            assertEquals("stock.voucher.already-reversed", refusal(() -> stock.reverse("Test", "V1")));
            assertEquals("stock.voucher.already-posted", refusal(() -> post("V1", in("10", "100"))));
            assertBalance("1.000000", "100.0000", "100.000000");
            assertEquals(List.of(), stock.reverse("Test", "NEVER"));
            assertEquals(List.of(), post("EMPTY"));
        });
    }

    @Test
    void twoRequestsWithTheSameVoucherMoveStockOnce() throws Exception {
        cafe("stk-race");
        assertEquals(List.of("posted", "stock.voucher.already-posted"), overlapping("stk-race",
                () -> { post("V1", in("10", "100")); return "posted"; },
                () -> { post("V1", in("10", "100")); return "posted"; }));
        assertEquals(List.of("reversed", "stock.voucher.already-reversed"), overlapping("stk-race",
                () -> { stock.reverse("Test", "V1"); return "reversed"; },
                () -> { stock.reverse("Test", "V1"); return "reversed"; }));
        TenantContext.run("stk-race", () -> assertBalance("0.000000", "0.0000", "-"));
        assertLedgerAddsUp("stk-race");
    }

    @Test
    void aDocumentThatRollsBackLeavesNoMovement() {
        cafe("stk-rollback");
        LocalDate far = LocalDate.of(2031, 5, 6);   // its partition is created, and rolled back, with the posting
        TenantContext.run("stk-rollback", () -> {
            assertThrows(IllegalStateException.class, () -> tx.inTenantTx(conn -> {
                store.insert("ItemGroup", Map.of("code", "GONE", "title", "Gone"), "u");
                stock.post("Test", "V1", far, List.of(in("10", "100")));
                assertBalance("10.000000", "1000.0000", "100.000000");
                throw new IllegalStateException("the document fails after its stock moved");
            }));
            assertTrue(store.get("ItemGroup", "GONE").isEmpty());
            assertBalance("0.000000", "0.0000", "-");
            assertEquals(List.of(), ledger.entries(null, null, null, 10));
            assertEquals(1, stock.post("Test", "V1", far, List.of(in("10", "100"))).size());
            assertEquals("astra_stock_ledger_2031_05", partitionOf("V1"));
        });
    }

    // --- Concurrency ---

    @Test
    void salesOfTheSameItemsInOppositeOrderDoNotDeadlock() throws Exception {
        cafe("stk-busy");
        TenantContext.run("stk-busy", () -> post("IN", Movement.received("m", "MILK", "W1", n("100"), "L", n("30000")), Movement.received("b", "BEANS", "W1", n("40"), "KG", n("250000"))));
        List<Callable<String>> sales = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            String voucher = "S" + i;
            Movement milk = Movement.issued("m", "MILK", "W1", n("0.2"), "L");
            Movement beans = Movement.issued("b", "BEANS", "W1", n("0.018"), "KG");
            List<Movement> movements = i % 2 == 0 ? List.of(milk, beans) : List.of(beans, milk);
            sales.add(() -> { stock.post("Test", voucher, DAY, movements); return "sold"; });
        }
        assertEquals(List.of("sold"), atOnce("stk-busy", sales).stream().distinct().toList());
        TenantContext.run("stk-busy", () -> {
            assertBalance("MILK", "W1", "90.000000", "2700000.0000", "30000.000000");
            assertBalance("BEANS", "W1", "39.100000", "9775000.0000", "250000.000000");
        });
        assertLedgerAddsUp("stk-busy");
    }

    @Test
    void firstMovementsAtTheSameMomentAllCount() throws Exception {
        cafe("stk-first");
        List<Callable<String>> receipts = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String voucher = "V" + i;
            Movement milk = Movement.received("m", "MILK", "W1", n("1"), "L", n("10"));
            Movement beans = Movement.received("b", "BEANS", "W1", n("1"), "KG", n("20"));
            List<Movement> movements = i % 2 == 0 ? List.of(milk, beans) : List.of(beans, milk);
            receipts.add(() -> { stock.post("Test", voucher, LocalDate.of(2018, 1, 31), movements); return "in"; });   // a month without a partition, too
        }
        assertEquals(List.of("in"), atOnce("stk-first", receipts).stream().distinct().toList());
        TenantContext.run("stk-first", () -> {
            assertBalance("MILK", "W1", "20.000000", "200.0000", "10.000000");
            assertBalance("BEANS", "W1", "20.000000", "400.0000", "20.000000");
            assertEquals("astra_stock_ledger_2018_01", partitionOf("V0"));
        });
    }

    @Test
    void balancesAreRebuiltFromTheLedgerWhileStockMoves() throws Exception {
        cafe("stk-rebuild");
        TenantContext.run("stk-rebuild", () -> {
            post("V1", in("10", "100"));
            post("V2", in("10", "300"));
            stock.reverse("Test", "V2");
            tx.inTenantTx(conn -> {
                try (Statement st = conn.createStatement()) {
                    return st.executeUpdate("UPDATE astra_stock_balance SET qty = 77, value = 1, last_rate = 5");
                }
            });
            assertEquals(1, ledger.rebuildBalances());
            assertBalance("10.000000", "1000.0000", "100.000000");
        });
        List<Callable<String>> work = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String voucher = "S" + i;
            String warehouse = i % 3 == 0 ? "W2" : "W1";
            work.add(i % 10 == 9 ? () -> { ledger.rebuildBalances(); return "ok"; }
                    : () -> { post(voucher, Movement.issued("1", "MILK", warehouse, n("0.1"), "L")); return "ok"; });
        }
        assertEquals(List.of("ok"), atOnce("stk-rebuild", work).stream().distinct().toList());
        assertLedgerAddsUp("stk-rebuild");
        TenantContext.run("stk-rebuild", () -> assertEquals(n("6.400000"),   // 36 sales of 0.1
                stock.balance("MILK", "W1").qty().add(stock.balance("MILK", "W2").qty())));
    }

    // --- The table ---

    private String partitionOf(String voucher) {
        return tx.inTenantTx(conn -> {
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT tableoid::regclass::text FROM astra_stock_ledger WHERE voucher_no = '" + voucher + "' LIMIT 1")) {
                rs.next();
                return rs.getString(1);
            }
        });
    }

    @Test
    void theLedgerIsAppendOnlyEvenForItsOwner() throws SQLException {
        cafe("stk-sql");
        String partition = TenantContext.call("stk-sql", () -> {
            post("V1", in("10", "100"));
            return partitionOf("V1");
        });
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("SELECT set_config('astra.tenant', 'stk-sql', false)");
            try {
                for (String table : List.of("astra_stock_ledger", partition, "astra_stock_voucher_row")) {
                    SQLException update = assertThrows(SQLException.class, () -> st.executeUpdate("UPDATE " + table + " SET voucher_no = 'X'"));
                    assertTrue(update.getMessage().contains("append-only"), update.getMessage());
                    SQLException delete = assertThrows(SQLException.class, () -> st.executeUpdate("DELETE FROM " + table));
                    assertTrue(delete.getMessage().contains("append-only"), delete.getMessage());
                }
            } finally {
                st.execute("SELECT set_config('astra.tenant', '', false)");
            }
        }
    }

    @Test
    void sqlOfOneTenantSeesNoStockOfAnother() throws SQLException {
        cafe("stk-iso-a");
        cafe("stk-iso-b");
        TenantContext.run("stk-iso-a", () -> post("A1", in("1", "1")));
        String partition = TenantContext.call("stk-iso-b", () -> {
            post("B1", in("10", "100"));
            assertEquals("B1", ledger.entries(null, null, null, 10).getFirst().get("voucher_no"));
            assertEquals(1, stock.balances("W1").size());
            return partitionOf("B1");
        });
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("SELECT set_config('astra.tenant', 'stk-iso-a', false)");
            try {
                for (String table : List.of("astra_stock_ledger", partition, "astra_stock_voucher_row", "astra_stock_balance")) {
                    try (ResultSet rs = st.executeQuery("SELECT count(*), count(*) FILTER (WHERE tenant_id = 'stk-iso-b') FROM " + table)) {
                        rs.next();
                        assertEquals(1, rs.getInt(1), table);
                        assertEquals(0, rs.getInt(2), table);
                    }
                }
                SQLException planted = assertThrows(SQLException.class, () -> st.executeUpdate(
                        "INSERT INTO astra_stock_balance (tenant_id, item, warehouse, qty) VALUES ('stk-iso-b', 'X', 'W1', 1)"));
                assertTrue(planted.getMessage().contains("row-level security"), planted.getMessage());
            } finally {
                st.execute("SELECT set_config('astra.tenant', '', false)");
            }
        }
    }

    // --- What may move ---

    @Test
    void movementsThatMakeNoSenseAreRefusedWhole() {
        cafe("stk-rules");
        TenantContext.run("stk-rules", () -> {
            for (String qty : List.of("0", "-1", "0.0000001", "1000000000000", "1e60000000", "1e-60000000")) {
                assertEquals("stock.qty.invalid", refusal(() -> post("X", in(qty, "1"))), qty);
                assertEquals("stock.qty.invalid", refusal(() -> post("X", out(qty))), qty);
            }
            for (String rate : List.of("-1", "0.0000001", "1000000000000", "1e60000000")) assertEquals("stock.cost.invalid", refusal(() -> post("X", in("1", rate))), rate);
            assertEquals("stock.cost.invalid", refusal(() -> post("X", Movement.receivedFor("1", "MILK", "W1", n("1"), "L", n("0.00001")))));
            assertEquals("stock.balance.out-of-range", refusal(() -> post("X", in("999999999999", "999999999999"))));
            assertEquals("stock.voucher.row-repeated", refusal(() -> post("X", in("1", "1"), out("1"))));
            assertEquals("stock.item.unknown", refusal(() -> post("X", Movement.issued("1", "NONE", "W1", n("1"), "L"))));
            assertEquals("stock.item.unknown", refusal(() -> post("X", Movement.issued("1", null, "W1", n("1"), "L"))));
            assertEquals("stock.item.not-stocked", refusal(() -> post("X", Movement.issued("1", "LATTE", "W1", n("1"), "CUP"))));
            assertEquals("stock.item.unit", refusal(() -> post("X", Movement.issued("1", "MILK", "W1", n("1"), "ML"))));
            assertEquals("stock.warehouse.unknown", refusal(() -> post("X", Movement.issued("1", "MILK", "NONE", n("1"), "L"))));

            // Everything wrong at once is reported at once, and the good row does not move without the others
            store.update("Warehouse", "W2", Map.of("active", false));
            DocValidationException refused = assertThrows(DocValidationException.class, () -> post("X", in("1", "1"),
                    Movement.issued("2", "LATTE", "W2", n("1"), "CUP"), Movement.issued("3", "NONE", "W1", n("1"), "L")));
            assertEquals(List.of("stock.item.not-stocked", "stock.item.unknown", "stock.warehouse.inactive"), refused.messages().stream().map(Message::code).toList());
            assertEquals(List.of(), ledger.balanceRows(null, null));
            assertEquals(1, post("X", in("1", "0")).size());   // the voucher is still free, and a gift costs nothing
        });
    }

    @Test
    void itemsOfAnotherTenantDoNotMove() {
        cafe("stk-own-a");
        TenantContext.run("stk-own-b", () -> assertEquals("stock.item.unknown", refusal(() -> post("V1", in("1", "1")))));
    }

    // --- The item's own settings ---

    @Test
    @TestSecurity(user = "u-admin", roles = "/tenants/stk-unit/admin")
    void theStockUnitIsFixedByTheFirstMovement() {
        cafe("stk-unit");
        in("stk-unit").body("{\"stock_unit\":\"ML\"}").put("/api/doc/Item/MILK").then().statusCode(200);
        in("stk-unit").body("{\"stock_unit\":\"L\"}").put("/api/doc/Item/MILK").then().statusCode(200);
        TenantContext.run("stk-unit", () -> {
            post("V1", in("1", "1"));
            stock.reverse("Test", "V1");
        });
        in("stk-unit").body("{\"stock_unit\":\"ML\"}").put("/api/doc/Item/MILK").then().statusCode(422)
                .body("details.code", contains("erp.item.stock-unit-in-use")).body("details[0].field", equalTo("stock_unit"));
        in("stk-unit").body("{\"title\":\"Fresh milk\",\"stock_unit\":\"L\"}").put("/api/doc/Item/MILK").then().statusCode(200);
        in("stk-unit").body("{\"stock_unit\":\"L\"}").put("/api/doc/Item/BEANS").then().statusCode(200);   // another item is free to change
    }

    @Test
    void aFirstMovementAndAChangeOfUnitCannotBothHappen() throws Exception {
        cafe("stk-unitrace");
        Callable<String> change = () -> { store.update("Item", "MILK", Map.of("stock_unit", "ML")); return "changed"; };
        Callable<String> move = () -> { post("V1", in("1", "1")); return "moved"; };
        assertEquals(List.of("changed", "stock.item.unit"), overlapping("stk-unitrace", change, move));
        TenantContext.run("stk-unitrace", () -> store.update("Item", "MILK", Map.of("stock_unit", "L")));
        assertEquals(List.of("moved", "erp.item.stock-unit-in-use"), overlapping("stk-unitrace", move, change));
    }

    @Test
    void anItemWithStockStaysStocked() throws Exception {
        cafe("stk-stocked");
        Callable<String> off = () -> { store.update("Item", "MILK", Map.of("stocked", false)); return "off"; };
        assertEquals(List.of("moved", "erp.item.stock-left"), overlapping("stk-stocked", () -> { post("V1", in("1", "1")); return "moved"; }, off));
        TenantContext.run("stk-stocked", () -> post("V2", out("2")));
        assertEquals("erp.item.stock-left", outcome("stk-stocked", off));   // owing stock counts as well
        TenantContext.run("stk-stocked", () -> post("V3", in("1", "1")));
        assertEquals("off", outcome("stk-stocked", off));
        TenantContext.run("stk-stocked", () -> assertEquals("stock.item.not-stocked", refusal(() -> post("V4", in("1", "1")))));
    }

    @Test
    void theBaseCurrencyIsFixedByTheFirstMovement() {
        cafe("stk-currency");
        TenantContext.run("stk-currency", () -> {
            store.insert("TenantSettings", Map.of("base_currency", "USD"), "u");
            post("V1", in("1", "1"));
            assertEquals("tenant.currency.in-use", refusal(() -> store.update("TenantSettings", "settings", Map.of("base_currency", "VND"))));
        });
    }

    // --- Who may read it ---

    @Test
    @TestSecurity(user = "u-many", roles = {"/tenants/stk-acl-1/cashier", "/tenants/stk-acl-2/release-bot", "/tenants/stk-acl-3/store-manager",
            "/tenants/stk-acl-4/accountant", "/tenants/stk-acl-5/admin"})
    void costsAreForWhoeverMayReadWarehouses() {
        for (int i = 1; i <= 5; i++) {
            String tenant = "stk-acl-" + i;
            cafe(tenant);
            TenantContext.run(tenant, () -> post("V1", in("10", "100"), Movement.received("2", "BEANS", "W2", n("1"), "KG", n("7"))));
            for (String url : List.of("/api/stock/balances", "/api/stock/entries", "/api/stock/entries?item=MILK")) {
                if (i <= 2) in(tenant).get(url).then().statusCode(403).body("code", equalTo("permission.read"));
                else in(tenant).get(url).then().statusCode(200);
            }
        }
        in("stk-acl-1").get("/api/doc/Item/MILK").then().statusCode(200);   // the cashier does read items
        in("stk-acl-3").get("/api/stock/balances?warehouse=W1").then().body("$", hasSize(1))
                .body("[0].item", equalTo("MILK")).body("[0].qty", equalTo(10.0f)).body("[0].value", equalTo(1000.0f)).body("[0].last_rate", equalTo(100.0f));
        in("stk-acl-3").get("/api/stock/entries?voucher_no=V1&limit=-5").then().statusCode(200).body("$", hasSize(1))
                .body("[0].kind", equalTo("Movement")).body("[0].item", equalTo("BEANS")).body("[0].posting_date", equalTo("2026-12-24"));
    }

    @Test
    void aBalanceThatNeverMovedIsZero() {
        cafe("stk-zero");
        TenantContext.run("stk-zero", () -> {
            assertBalance("0.000000", "0.0000", "-");
            assertNull(stock.balance("NONE", "W1").lastRate());
            assertEquals(List.of(), stock.balances("W1"));
            assertFalse(stock.hasMoved("MILK"));
        });
    }
}
