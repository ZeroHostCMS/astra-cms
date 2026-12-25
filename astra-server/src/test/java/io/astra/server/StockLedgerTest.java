package io.astra.server;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.stock.StockLedgerStore;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.i18n.Message;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.ledger.GeneralLedger.Entry;
import io.astra.spi.stock.StockLedger;
import io.astra.spi.stock.StockLedger.Balance;
import io.astra.spi.stock.StockLedger.Kind;
import io.astra.spi.stock.StockLedger.Movement;
import io.astra.spi.stock.StockLedger.Posted;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
    @Inject GeneralLedger books;
    @Inject TenantTransactions tx;
    @Inject BusinessClock clock;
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
            List<Map<String, Object>> stored = allBalances();
            assertFalse(stored.isEmpty());
            assertEquals(stored.size(), ledger.rebuildBalances());
            assertEquals(stored, allBalances());
        });
    }

    private List<Map<String, Object>> allBalances() { return ledger.balancePage(null, null, null, 1000).rows(); }

    private static String partitionName(LocalDate day) { return "astra_stock_ledger_" + day.format(DateTimeFormatter.ofPattern("yyyy_MM")); }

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
            assertEquals(List.of("MOVEMENT 5.000000 33000.500000 165003.0000"), shown(post("V2", in("5", "33000.5"))));
            assertBalance("15.000000", "465003.0000", "33000.500000");
            // 33000.5 × 5 = 165002.5 is 165003 in đồng, and 465003 × 4 ÷ 15 = 124000.8
            assertEquals(List.of("MOVEMENT -4.000000 31000.250000 -124001.0000"), shown(post("V3", out("4"))));
            assertBalance("11.000000", "341002.0000", "33000.500000");
            // The 11 left cost all their 341002, the 2 that are missing cost the last known 33000.5 each
            assertEquals(List.of("MOVEMENT -13.000000 31307.923077 -407003.0000"), shown(post("V4", out("13"))));
            assertBalance("-2.000000", "-66001.0000", "33000.500000");
            assertEquals(List.of("MOVEMENT -0.500000 33000.000000 -16500.0000"), shown(post("V5", out("0.5"))));
            assertBalance("-2.500000", "-82501.0000", "33000.500000");
            // 1 of the 2.5 is settled: it was taken for 33000.5 and cost 36000
            assertEquals(List.of("MOVEMENT 1.000000 36000.000000 36000.0000", "REVALUATION 0.000000 - -3000.0000"), shown(post("V6", in("1", "36000"))));
            assertBalance("-1.500000", "-49501.0000", "36000.000000");
            // The other 1.5 were taken for 33000.5 and cost 35000; the 2.5 left over are worth 35000 each
            assertEquals(List.of("MOVEMENT 4.000000 35000.000000 140000.0000", "REVALUATION 0.000000 - -2999.0000"), shown(post("V7", in("4", "35000"))));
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
            assertEquals("-3.0000", post("V2", out("1")).getFirst().value().toPlainString());
            assertEquals("-4.0000", post("V3", out("1")).getFirst().value().toPlainString());   // 7 ÷ 2 = 3.5
            assertEquals("-3.0000", post("V4", out("1")).getFirst().value().toPlainString());   // the last one takes what is left
            assertBalance("0.000000", "0.0000", "3.333333");
        });
    }

    @Test
    void aTransferMovesTheExactValue() {
        cafe("stk-transfer");
        TenantContext.run("stk-transfer", () -> {
            post("V1", Movement.receivedFor("1", "MILK", "W1", n("3000000"), "L", n("10000000")));
            post("V2", Movement.issued("1", "MILK", "W2", n("1"), "L"));   // W2 is short of one litre, at no known rate
            // 10000000 × 1000000 ÷ 3000000; the rest of the đồng stays in W1
            List<Posted> moved = post("V3", Movement.issued("out", "MILK", "W1", n("1000000"), "L"), Movement.transferred("in", "MILK", "W2", n("1000000"), "L", "out"));
            assertEquals(List.of("MOVEMENT -1000000.000000 3.333333 -3333333.0000", "MOVEMENT 1000000.000000 3.333333 3333333.0000", "REVALUATION 0.000000 - -3.0000"), shown(moved));
            assertBalance("MILK", "W1", "2000000.000000", "6666667.0000", "3.333333");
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
            // 1 at 1000 and 19 at 1, then 10 sold for 510. Without the dear one 9 are left with -491: they are worth 1 each
            post("A", in("1", "1000"));
            post("B", in("19", "1"));
            post("S", out("10"));
            assertEquals(List.of("REVERSAL -1.000000 1000.000000 -1000.0000", "REVALUATION 0.000000 - 500.0000"), shown(stock.reverse("Test", "A")));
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

    @Test
    void goodsLeftByAReversalKeepAPossibleCost() {
        cafe("stk-absurd");
        TenantContext.run("stk-absurd", () -> {
            // Sold before anybody knew a cost, then bought at 30000, then the sale is cancelled: 10 came back for nothing
            post("S", out("10"));
            post("A", in("10", "30000"));
            assertEquals(List.of("REVERSAL 10.000000 0.000000 0.0000", "REVALUATION 0.000000 - 300000.0000"), shown(stock.reverse("Test", "S")));
            assertBalance("10.000000", "300000.0000", "30000.000000");

            // 9 at 20000 and 11 at 40000, 10 sold for 310000. Without the first receipt 1 is left, with 130000
            post("B", Movement.received("1", "BEANS", "W1", n("9"), "KG", n("20000")));
            post("C", Movement.received("1", "BEANS", "W1", n("11"), "KG", n("40000")));
            post("T", Movement.issued("1", "BEANS", "W1", n("10"), "KG"));
            assertEquals(List.of("REVERSAL -9.000000 20000.000000 -180000.0000", "REVALUATION 0.000000 - -90000.0000"), shown(stock.reverse("Test", "B")));
            assertBalance("BEANS", "W1", "1.000000", "40000.0000", "40000.000000");

            // Old stock at 10 and one bought at 100: cancelling a sale is no reason to revalue all of it to 100
            post("D", Movement.received("1", "MILK", "W2", n("100"), "L", n("10")));
            post("E", Movement.received("1", "MILK", "W2", n("1"), "L", n("100")));
            post("U", Movement.issued("1", "MILK", "W2", n("1"), "L"));   // 1100 ÷ 101 = 10.89
            post("V", Movement.issued("1", "MILK", "W2", n("1"), "L"));
            assertEquals(List.of("REVERSAL 1.000000 11.000000 11.0000"), shown(stock.reverse("Test", "U")));
            assertBalance("MILK", "W2", "100.000000", "1089.0000", "100.000000");
        });
        assertLedgerAddsUp("stk-absurd");
    }

    @Test
    void onlyAPurchaseChangesTheLastKnownRate() {
        cafe("stk-rate");
        TenantContext.run("stk-rate", () -> {
            post("A", Movement.receivedFor("1", "MILK", "W1", n("2"), "L", n("0")));
            assertBalance("2.000000", "0.0000", "-");
            post("B", Movement.receivedFor("1", "MILK", "W1", n("2"), "L", n("100")));   // better than nothing
            post("C", Movement.receivedFor("1", "MILK", "W1", n("2"), "L", n("400")));
            assertBalance("6.000000", "500.0000", "50.000000");
            post("D", in("1", "70"));
            post("E", Movement.received("1", "MILK", "W2", n("5"), "L", n("10")));
            post("F", Movement.issued("out", "MILK", "W2", n("5"), "L"), Movement.transferred("in", "MILK", "W1", n("5"), "L", "out"));
            post("G", Movement.receivedFor("1", "MILK", "W1", n("1"), "L", n("0")));
            assertBalance("13.000000", "620.0000", "70.000000");
        });
        assertLedgerAddsUp("stk-rate");
        TenantContext.run("stk-rate", () -> {
            stock.reverse("Test", "D");
            assertBalance("12.000000", "550.0000", "50.000000");
        });
        assertLedgerAddsUp("stk-rate");
        TenantContext.run("stk-rate", () -> {
            stock.reverse("Test", "B");
            assertBalance("10.000000", "450.0000", "200.000000");
        });
        assertLedgerAddsUp("stk-rate");
    }

    @Test
    void freeGoodsDoNotMakeTheItemFree() {
        cafe("stk-free");
        TenantContext.run("stk-free", () -> {
            post("A", in("10", "30000"));
            post("B", in("1", "0"));
            assertBalance("11.000000", "300000.0000", "30000.000000");
            // The 11 in stock cost their 300000, the 2 that are missing 30000 each
            assertEquals(List.of("MOVEMENT -13.000000 27692.307692 -360000.0000"), shown(post("S", out("13"))));
            assertBalance("-2.000000", "-60000.0000", "30000.000000");

            // 9 at 20000, 11 at 40000 and a free one: 620000 for 21. 11 sold take 324761.9 of it, and without the first
            // receipt 1 is left, with 115238
            post("C", Movement.received("1", "BEANS", "W1", n("9"), "KG", n("20000")));
            post("D", Movement.received("1", "BEANS", "W1", n("11"), "KG", n("40000")));
            post("E", Movement.received("1", "BEANS", "W1", n("1"), "KG", n("0")));
            assertEquals("-324762.0000", post("T", Movement.issued("1", "BEANS", "W1", n("11"), "KG")).getFirst().value().toPlainString());
            assertEquals(List.of("REVERSAL -9.000000 20000.000000 -180000.0000", "REVALUATION 0.000000 - -75238.0000"), shown(stock.reverse("Test", "C")));
            assertBalance("BEANS", "W1", "1.000000", "40000.0000", "40000.000000");

            // With 10 sold for 295238, 2 are left with 144762: 72381 each is less than twice 40000, so it stands
            post("F", Movement.received("1", "BEANS", "W2", n("9"), "KG", n("20000")));
            post("G", Movement.received("1", "BEANS", "W2", n("11"), "KG", n("40000")));
            post("H", Movement.receivedFor("1", "BEANS", "W2", n("1"), "KG", n("0")));   // free by its total value
            assertEquals("-295238.0000", post("U", Movement.issued("1", "BEANS", "W2", n("10"), "KG")).getFirst().value().toPlainString());
            assertEquals(List.of("REVERSAL -9.000000 20000.000000 -180000.0000"), shown(stock.reverse("Test", "F")));
            assertBalance("BEANS", "W2", "2.000000", "144762.0000", "40000.000000");

            // Only free goods: no rate is known, before and after one of them is taken back
            post("I", Movement.received("1", "MILK", "W2", n("1"), "L", n("0")));
            post("J", Movement.receivedFor("1", "MILK", "W2", n("1"), "L", n("0")));
            assertBalance("MILK", "W2", "2.000000", "0.0000", "-");
            stock.reverse("Test", "I");
            assertBalance("MILK", "W2", "1.000000", "0.0000", "-");
        });
        assertLedgerAddsUp("stk-free");
        TenantContext.run("stk-free", () -> {
            stock.reverse("Test", "D");   // the latest purchase goes and leaves none: C went before it
            assertNull(stock.balance("BEANS", "W1").lastRate());
        });
        assertLedgerAddsUp("stk-free");
    }

    @Test
    void aTinyQuantityOfGreatValueCanLeave() {
        cafe("stk-tiny");
        TenantContext.run("stk-tiny", () -> {
            post("A", Movement.receivedFor("1", "MILK", "W1", n("0.000001"), "L", n("99999999999999")));
            assertEquals("-99999999999999.0000", post("B", out("0.000001")).getFirst().value().toPlainString());
            assertBalance("0.000000", "0.0000", "99999999999999000000.000000");
            assertEquals("stock.balance.out-of-range", refusal(() -> post("C", out("1"))));
        });
        assertLedgerAddsUp("stk-tiny");
    }

    private static Movement counted(String qty) { return Movement.counted("1", "MILK", "W1", n(qty), "L"); }

    @Test
    void aCountMovesTheDifferenceAtTheAverage() {
        cafe("stk-count");
        TenantContext.run("stk-count", () -> {
            post("V1", in("10", "100"));
            post("V2", in("10", "200"));
            assertEquals(List.of("MOVEMENT 2.000000 150.000000 300.0000"), shown(post("C1", counted("22"))));
            assertBalance("22.000000", "3300.0000", "200.000000");   // finding goods says nothing about their price
            assertEquals(List.of("MOVEMENT -22.000000 150.000000 -3300.0000"), shown(post("C2", counted("0"))));
            assertEquals(List.of("MOVEMENT 3.000000 200.000000 600.0000"), shown(post("C3", counted("3"))));   // no average is left
            assertEquals(List.of("REVERSAL -3.000000 200.000000 -600.0000"), shown(stock.reverse("Test", "C3")));

            // 4 short, estimated at 200; the next purchase tells 500, and a count after it keeps the estimate for what is gone
            post("V3", out("4"));
            post("V4", Movement.received("1", "MILK", "W1", n("1"), "L", n("500")));
            assertBalance("-3.000000", "-600.0000", "500.000000");
            assertEquals(List.of("MOVEMENT 5.000000 320.000000 1600.0000"), shown(post("C4", counted("2"))));   // 600 taken back, 2 × 500 found
            assertBalance("2.000000", "1000.0000", "500.000000");

            assertEquals("stock.qty.count-invalid", refusal(() -> post("C5", counted("-1"))));
            assertEquals("stock.qty.count-invalid", refusal(() -> post("C5", counted("0.0000001"))));
        });
        assertLedgerAddsUp("stk-count");
    }

    @Test
    void goodsFoundWithWorthlessOnesDoNotGiveThemAValue() {
        cafe("stk-found");
        TenantContext.run("stk-found", () -> {
            post("V1", in("1", "100"));
            post("V2", out("1"));
            post("V3", in("10", "0"));
            assertEquals(List.of("MOVEMENT 1.000000 100.000000 100.0000"), shown(post("C1", counted("11"))));
        });
        assertLedgerAddsUp("stk-found");
    }

    @Test
    void aCountWithoutADifferenceLeavesNoRowAndStillPostsOnce() {
        cafe("stk-same");
        TenantContext.run("stk-same", () -> {
            post("V1", in("10", "100"));
            assertEquals(List.of(), post("C1", counted("10"), Movement.counted("2", "BEANS", "W2", n("0"), "KG")));
            assertEquals(1, allBalances().size());   // nothing ever moved in W2
            assertEquals("stock.voucher.already-posted", refusal(() -> post("C1", counted("3"))));
            assertEquals(List.of(), stock.reverse("Test", "C1"));
            assertEquals("stock.voucher.already-reversed", refusal(() -> stock.reverse("Test", "C1")));
            assertBalance("10.000000", "1000.0000", "100.000000");
        });
        assertLedgerAddsUp("stk-same");
    }

    @Test
    void aPurchaseForATotalCostsExactlyThat() {
        cafe("stk-total");
        TenantContext.run("stk-total", () -> {
            assertEquals(List.of("MOVEMENT 3.000000 3333.333333 10000.0000"), shown(post("V1", Movement.purchased("1", "MILK", "W1", n("3"), "L", n("10000")))));
            assertBalance("3.000000", "10000.0000", "3333.333333");
            post("V2", in("1", "50"));
            post("V3", Movement.purchased("1", "MILK", "W1", n("1"), "L", n("70")));
            assertBalance("5.000000", "10120.0000", "70.000000");   // a price of today, unlike goods returned
            post("V4", Movement.purchased("1", "MILK", "W1", n("1"), "L", n("0")));
            assertBalance("6.000000", "10120.0000", "70.000000");
            stock.reverse("Test", "V3");
            assertEquals("50.000000", stock.balance("MILK", "W1").lastRate().toPlainString());
        });
        assertLedgerAddsUp("stk-total");
    }

    // --- Both ledgers ---

    private static final String INVENTORY = "156";

    /** Posts to the general ledger what a document would: each row it was given once, as it is. */
    private void book(String voucher, List<Posted> rows) {
        List<Entry> entries = new ArrayList<>();
        for (Posted p : rows) {
            BigDecimal amount = p.value().abs();
            entries.add(p.value().signum() > 0 ? Entry.debit(INVENTORY, null, amount) : Entry.debit("632", null, amount));
            entries.add(p.value().signum() > 0 ? Entry.credit("331", null, amount) : Entry.credit(INVENTORY, null, amount));
        }
        books.post("Test", voucher, DAY, entries, null);
    }

    private static boolean far(BigDecimal value, BigDecimal qty, BigDecimal otherValue, BigDecimal otherQty) {
        BigDecimal one = value.multiply(otherQty);
        BigDecimal other = otherValue.multiply(qty);
        return one.compareTo(other.add(other)) > 0 || other.compareTo(one.add(one)) > 0;
    }

    /** Random vouchers and reversals, each posted to both ledgers in đồng: the inventory account is the value in stock after every one. */
    @Test
    void theInventoryAccountEqualsTheStockAfterEveryVoucher() {
        cafe("stk-books");
        TenantContext.run("stk-books", () -> {
            for (String account : List.of(INVENTORY, "331", "632")) {
                store.insert("Account", Map.of("account_number", account, "account_name", account, "root_type", account.equals("632") ? "Expense" : "Asset"), "fixture");
            }
            Random random = new Random(20261224);
            Map<String, String> units = Map.of("MILK", "L", "BEANS", "KG");
            Map<String, Set<List<String>>> open = new java.util.TreeMap<>();   // voucher → the places it touched
            Set<String> seen = new TreeSet<>();
            for (int i = 0; i < 150; i++) {
                String voucher = "R" + i;
                if (!open.isEmpty() && random.nextInt(4) == 0) {
                    voucher = List.copyOf(open.keySet()).get(random.nextInt(open.size()));
                    Set<List<String>> places = open.remove(voucher);
                    Map<List<String>, Balance> before = new java.util.HashMap<>();
                    for (List<String> p : places) before.put(p, stock.balance(p.get(0), p.get(1)));
                    List<Posted> rows = stock.reverse("Test", voucher);
                    books.reverse("Test", voucher);
                    List<Posted> corrections = rows.stream().filter(p -> p.kind() == Kind.REVALUATION).toList();
                    book(voucher, corrections);
                    seen.add(corrections.isEmpty() ? "reversal" : "corrected reversal");
                    for (List<String> p : places) {
                        Balance was = before.get(p);
                        Balance is = stock.balance(p.get(0), p.get(1));
                        if (is.qty().signum() <= 0 || is.lastRate() == null || is.lastRate().signum() == 0) continue;
                        boolean possible = !far(is.value(), is.qty(), is.lastRate(), BigDecimal.ONE)
                                || is.value().compareTo(is.qty().multiply(is.lastRate()).setScale(0, java.math.RoundingMode.HALF_UP)) == 0
                                || was.qty().signum() > 0 && far(was.value(), was.qty(), is.lastRate(), BigDecimal.ONE) && !far(is.value(), is.qty(), was.value(), was.qty());
                        assertTrue(possible, "after " + voucher + ": " + was + " became " + is);
                    }
                } else {
                    List<Movement> movements = new ArrayList<>();
                    Set<List<String>> places = new java.util.HashSet<>();
                    for (int k = random.nextInt(1, 5), row = 0; k > 0; k--, row++) {
                        String item = random.nextBoolean() ? "MILK" : "BEANS";
                        String unit = units.get(item);
                        boolean first = random.nextBoolean();
                        String warehouse = first ? "W1" : "W2";
                        BigDecimal qty = BigDecimal.valueOf(random.nextInt(1, 9_000_000), 6);
                        places.add(List.of(item, warehouse));
                        boolean free = random.nextInt(4) == 0;
                        switch (random.nextInt(9)) {
                            case 0, 1 -> {
                                movements.add(Movement.received("" + row, item, warehouse, qty, unit, free ? BigDecimal.ZERO : BigDecimal.valueOf(random.nextInt(50_000_000), 3)));
                                if (free) seen.add("free receipt");
                            }
                            case 2 -> movements.add(Movement.receivedFor("" + row, item, warehouse, qty, unit, free ? BigDecimal.ZERO : BigDecimal.valueOf(random.nextInt(100_000))));
                            case 3 -> {
                                String other = first ? "W2" : "W1";
                                places.add(List.of(item, other));
                                movements.add(Movement.issued(row + "-out", item, warehouse, qty, unit));
                                movements.add(Movement.transferred(row + "-in", item, other, qty, unit, row + "-out"));
                                seen.add("transfer");
                            }
                            case 4 -> {
                                movements.add(Movement.purchased("" + row, item, warehouse, qty, unit, BigDecimal.valueOf(random.nextInt(free ? 1 : 300_000))));
                                seen.add("purchase for a total");
                            }
                            case 5 -> {
                                movements.add(Movement.counted("" + row, item, warehouse, free ? BigDecimal.ZERO : qty, unit));
                                seen.add("count");
                            }
                            default -> movements.add(Movement.issued("" + row, item, warehouse, qty, unit));
                        }
                    }
                    List<Posted> rows = stock.post("Test", voucher, DAY, movements);
                    book(voucher, rows);
                    open.put(voucher, places);
                    if (rows.stream().anyMatch(p -> p.kind() == Kind.REVALUATION)) seen.add("shortage settled");
                }
                BigDecimal inStock = BigDecimal.ZERO;
                for (Map<String, Object> b : allBalances()) inStock = inStock.add((BigDecimal) b.get("value"));
                assertEquals(0, inStock.compareTo(books.balance(INVENTORY, null)), "after " + voucher + ": " + inStock + " in stock, " + books.balance(INVENTORY, null) + " in the books");
            }
            assertEquals(Set.of("transfer", "purchase for a total", "count", "free receipt", "shortage settled", "reversal", "corrected reversal"), seen);
        });
        assertLedgerAddsUp("stk-books");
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
        LocalDate far = LocalDate.now().plusMonths(8);   // its partition is created, and rolled back, with the posting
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
            assertEquals(partitionName(far), partitionOf("V1"));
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
        LocalDate old = LocalDate.now().minusYears(9);   // a month without a partition, too
        List<Callable<String>> receipts = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String voucher = "V" + i;
            Movement milk = Movement.received("m", "MILK", "W1", n("1"), "L", n("10"));
            Movement beans = Movement.received("b", "BEANS", "W1", n("1"), "KG", n("20"));
            List<Movement> movements = i % 2 == 0 ? List.of(milk, beans) : List.of(beans, milk);
            receipts.add(() -> { stock.post("Test", voucher, old, movements); return "in"; });
        }
        assertEquals(List.of("in"), atOnce("stk-first", receipts).stream().distinct().toList());
        TenantContext.run("stk-first", () -> {
            assertBalance("MILK", "W1", "20.000000", "200.0000", "10.000000");
            assertBalance("BEANS", "W1", "20.000000", "400.0000", "20.000000");
            assertEquals(partitionName(old), partitionOf("V0"));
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

    /** The first posting of a month creates a table while its transaction is open; that must stop nobody but who needs the same table. */
    @Test
    void aNewMonthHoldsUpNobodyElse() throws Exception {
        cafe("stk-month-a");
        cafe("stk-month-b");
        LocalDate month = LocalDate.now().minusYears(8);
        TenantContext.run("stk-month-a", () -> store.insert("TenantSettings", Map.of("base_currency", "VND"), "u"));
        TenantContext.run("stk-month-b", () -> post("IN", in("10", "100")));
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch created = new CountDownLatch(1);
        CountDownLatch others = new CountDownLatch(1);
        Callable<String> openReader = () -> TenantContext.call("stk-month-b", () -> tx.inTenantTx(conn -> {
            ledger.entries(null, null, null, 10);
            reading.countDown();
            return created.await(20, TimeUnit.SECONDS) ? "read" : "the reader held the new month up";
        }));
        Callable<String> opener = () -> {
            reading.await();
            return tx.inTenantTx(conn -> {
                stock.post("Test", "FIRST", month, List.of(in("1", "1")));
                created.countDown();
                return others.await(20, TimeUnit.SECONDS) ? "posted" : "the new month held the others up";
            });
        };
        Callable<String> otherTenant = () -> {
            created.await();
            TenantContext.run("stk-month-b", () -> {
                ledger.entries(null, null, null, 10);
                post("OUT", out("1"));
                stock.reverse("Test", "OUT");
            });
            others.countDown();
            return "went on";
        };
        // This one does wait for the table, and holds its own balance meanwhile, so it moves another item than the tenant's other sale
        Callable<String> sameMonth = () -> {
            created.await();
            return TenantContext.call("stk-month-b", () -> { stock.post("Test", "OLD", month, List.of(Movement.received("1", "BEANS", "W1", n("1"), "KG", n("1")))); return "posted"; });
        };
        Callable<String> rebuild = () -> { created.await(); return "rebuilt " + ledger.rebuildBalances(); };
        Callable<String> unit = () -> { created.await(); store.update("Item", "MILK", Map.of("stock_unit", "ML")); return "changed"; };
        Callable<String> currency = () -> { created.await(); store.update("TenantSettings", "settings", Map.of("base_currency", "USD")); return "changed"; };
        assertEquals(List.of("read", "posted", "went on", "posted", "rebuilt 1", "erp.item.stock-unit-in-use", "tenant.currency.in-use"),
                atOnce("stk-month-a", List.of(openReader, opener, otherTenant, sameMonth, rebuild, unit, currency)));
        TenantContext.run("stk-month-a", () -> assertEquals(partitionName(month), partitionOf("FIRST")));
        assertLedgerAddsUp("stk-month-a");
        assertLedgerAddsUp("stk-month-b");
    }

    @Test
    void newMonthsNeverDeadlockWithWhatWaitsForPostings() throws Exception {
        cafe("stk-months-a");
        cafe("stk-months-b");
        for (String tenant : List.of("stk-months-a", "stk-months-b")) {
            TenantContext.run(tenant, () -> {
                store.insert("TenantSettings", Map.of("base_currency", "VND"), "u");
                post("IN", in("10", "100"));
            });
        }
        for (int i = 0; i < 12; i++) {
            LocalDate month = LocalDate.now().minusYears(7).plusMonths(i);
            String voucher = "V" + i;
            List<Callable<String>> work = new ArrayList<>();
            for (String tenant : List.of("stk-months-a", "stk-months-b")) {
                work.add(() -> TenantContext.call(tenant, () -> { stock.post("Test", voucher, month, List.of(out("0.1"))); return "ok"; }));
                work.add(() -> TenantContext.call(tenant, () -> { post(voucher + "-x", out("0.1")); stock.reverse("Test", voucher + "-x"); return "ok"; }));
                work.add(() -> TenantContext.call(tenant, () -> { ledger.rebuildBalances(); return "ok"; }));
                work.add(() -> TenantContext.call(tenant, () -> refusal(() -> store.update("Item", "MILK", Map.of("stock_unit", "ML")))));
                work.add(() -> TenantContext.call(tenant, () -> refusal(() -> store.update("TenantSettings", "settings", Map.of("base_currency", "USD")))));
            }
            assertEquals(Set.of("ok", "erp.item.stock-unit-in-use", "tenant.currency.in-use"), Set.copyOf(atOnce("stk-months-a", work)), "round " + i);
        }
        assertLedgerAddsUp("stk-months-a");
        assertLedgerAddsUp("stk-months-b");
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
        LocalDate late = LocalDate.now().plusMonths(10);   // a partition made by a posting, not at startup
        String partition = TenantContext.call("stk-sql", () -> {
            post("V1", in("10", "100"));
            stock.post("Test", "V2", late, List.of(in("10", "100")));
            return partitionOf("V1");
        });
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("SELECT set_config('astra.tenant', 'stk-sql', false)");
            try {
                List<String> tables = new ArrayList<>(List.of("astra_stock_ledger", "astra_stock_voucher_row"));
                try (ResultSet rs = st.executeQuery("SELECT inhrelid::regclass::text FROM pg_inherits WHERE inhparent = 'astra_stock_ledger'::regclass")) {
                    while (rs.next()) tables.add(rs.getString(1));
                }
                assertTrue(tables.contains(partition), "partitions: " + tables);
                assertTrue(tables.contains(partitionName(late)), "partitions: " + tables);
                for (String table : tables) {
                    SQLException truncate = assertThrows(SQLException.class, () -> st.executeUpdate("TRUNCATE " + table), table);
                    assertTrue(truncate.getMessage().contains("append-only"), truncate.getMessage());
                }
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
            assertEquals(List.of(), allBalances());
            assertEquals(1, post("X", in("1", "0")).size());   // the voucher is still free, and a gift costs nothing
        });
    }

    @Test
    void aRefusalThatTheCallerLivesWithLeavesNoBalanceBehind() throws Exception {
        cafe("stk-caught");
        Movement beans = Movement.received("2", "BEANS", "W1", n("1"), "KG", n("5"));
        TenantContext.run("stk-caught", () -> {
            post("A", Movement.received("1", "MILK", "W2", n("2"), "L", n("30000")));
            tx.inTenantTx(conn -> {
                assertEquals("stock.balance.out-of-range", refusal(() -> post("B", beans,
                        Movement.issued("3", "MILK", "W2", n("1"), "L"), in("999999999999", "999999999999"))));
                return null;
            });
            assertEquals(List.of("MILK W2"), allBalances().stream().map(b -> b.get("item") + " " + b.get("warehouse")).toList());
            assertBalance("MILK", "W2", "2.000000", "60000.0000", "30000.000000");
            assertFalse(stock.hasMoved("BEANS"));
        });
        // Whoever makes the first movement of the same goods meanwhile waits, and then finds nothing in the way
        CountDownLatch refused = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> caught = pool.submit(() -> TenantContext.run("stk-caught", () -> tx.inTenantTx(conn -> {
                refusal(() -> post("C", beans, in("999999999999", "999999999999")));
                refused.countDown();
                assertTrue(commit.await(30, TimeUnit.SECONDS));
                return null;
            })));
            try {
                assertTrue(refused.await(30, TimeUnit.SECONDS));
                Future<?> first = pool.submit(() -> TenantContext.run("stk-caught", () -> post("D", beans)));
                assertThrows(TimeoutException.class, () -> first.get(500, TimeUnit.MILLISECONDS));
                commit.countDown();
                caught.get(30, TimeUnit.SECONDS);
                first.get(30, TimeUnit.SECONDS);
            } finally {
                commit.countDown();
            }
        }
        TenantContext.run("stk-caught", () -> assertBalance("BEANS", "W1", "1.000000", "5.0000", "5.000000"));
        assertLedgerAddsUp("stk-caught");
    }

    @Test
    void aMistypedYearIsRefused() {
        cafe("stk-dates");
        TenantContext.run("stk-dates", () -> {
            LocalDate today = clock.today();
            for (LocalDate day : List.of(today.minusYears(10).minusDays(1), today.plusYears(1).plusDays(1), LocalDate.of(202, 6, 12), LocalDate.of(20261, 2, 24))) {
                assertEquals("stock.date.out-of-range", refusal(() -> stock.post("Test", "V", day, List.of(in("1", "1")))), day.toString());
            }
            assertEquals(1, stock.post("Test", "V1", today.minusYears(10), List.of(in("1", "1"))).size());
            assertEquals(1, stock.post("Test", "V2", today.plusYears(1), List.of(in("1", "1"))).size());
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
    @TestSecurity(user = "u-admin", roles = "/tenants/stk-page/admin")
    void balancesComeInPages() {
        cafe("stk-page");
        TenantContext.run("stk-page", () -> post("V1", Movement.received("1", "MILK", "W2", n("1"), "L", n("1")), Movement.received("2", "MILK", "W1", n("1"), "L", n("1")),
                Movement.received("3", "BEANS", "W2", n("1"), "KG", n("1"))));
        String next = in("stk-page").get("/api/stock/balances?limit=2").then().statusCode(200)
                .body("warehouse", contains("W1", "W2")).body("item", contains("MILK", "BEANS")).extract().header("X-Next-Cursor");
        Response last = in("stk-page").queryParam("after", next).get("/api/stock/balances?limit=2");
        last.then().statusCode(200).body("item", contains("MILK")).body("warehouse", contains("W2"));
        assertNull(last.header("X-Next-Cursor"));
        assertNull(in("stk-page").get("/api/stock/balances?limit=3").header("X-Next-Cursor"));
        in("stk-page").get("/api/stock/balances?limit=0").then().statusCode(200).body("$", hasSize(1));
        for (String broken : List.of("!", "bm9uZQ", "AAAA")) {
            in("stk-page").queryParam("after", broken).get("/api/stock/balances").then().statusCode(422).body("details[0].code", equalTo("doc.cursor.invalid"));
        }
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
