package io.astra.server;

import io.astra.doctype.ledger.LedgerStore;
import io.astra.doctype.stock.StockLedgerStore;
import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.stock.StockLedger.Balance;
import io.astra.spi.stock.StockLedger.Movement;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Goods received, issued, transferred and counted, with both ledgers worked out by hand. */
@QuarkusTest
class StockDocumentsTest {

    @Inject DocumentStore store;
    @Inject StockLedgerStore stock;
    @Inject LedgerStore books;
    @Inject TenantTransactions tx;

    // --- A café ---

    private static Map<String, Object> accounts(Object... warehouses) {
        return Map.of("inventory_account", "152", "cost_of_goods_sold", "632", "receipt_counterpart", "1111", "issue_expense", "642",
                "count_shortage", "1381", "count_surplus", "3381", "warehouses", List.of(warehouses));
    }

    private static Map<String, Object> at(String warehouse, String account) { return Map.of("warehouse", warehouse, "inventory_account", account); }

    /** MILK in litres and cartons of 12, BEANS in kilograms, CUPS in pieces and sleeves of 50; W1 and W2 on 152, W3 on 156. */
    private void cafe(String tenant) {
        TenantContext.run(tenant, () -> {
            for (String unit : List.of("L", "ML", "KG")) store.insert("UoM", Map.of("code", unit, "title", unit, "allow_fractions", true), "fixture");
            for (String unit : List.of("CARTON", "PC", "SLEEVE")) store.insert("UoM", Map.of("code", unit, "title", unit), "fixture");
            store.insert("ItemGroup", Map.of("code", "G", "title", "Group"), "fixture");
            item("MILK", "L", true, Map.of("unit", "CARTON", "factor", 12), Map.of("unit", "ML", "factor", 0.001));
            item("BEANS", "KG", true);
            item("CUPS", "PC", true, Map.of("unit", "SLEEVE", "factor", 50), Map.of("unit", "KG", "factor", 105));
            item("LATTE", "PC", false);
            for (String warehouse : List.of("W1", "W2", "W3")) store.insert("Warehouse", Map.of("code", warehouse, "title", warehouse), "fixture");
            Map.of("152", "Asset", "156", "Asset", "1111", "Asset", "331", "Liability", "1381", "Asset", "3381", "Liability", "632", "Expense", "642", "Expense", "811", "Expense")
                    .forEach((number, type) -> store.insert("Account", Map.of("account_number", number, "account_name", number, "root_type", type), "fixture"));
            store.insert("InventoryAccounts", accounts(at("W3", "156")), "fixture");
        });
    }

    @SafeVarargs
    private void item(String code, String unit, boolean stocked, Map<String, Object>... units) {
        store.insert("Item", Map.of("code", code, "title", code, "group", "G", "stock_unit", unit, "stocked", stocked, "units", List.of(units)), "fixture");
    }

    /** {@code item qty unit [cost]} */
    private static Map<String, Object> line(String text) {
        String[] p = text.split(" ");
        Map<String, Object> row = new LinkedHashMap<>(Map.of("item", p[0], "qty", new BigDecimal(p[1]), "unit", p[2]));
        if (p.length > 3) row.put("unit_cost", new BigDecimal(p[3]));
        return row;
    }

    private static Map<String, Object> entry(String purpose, String warehouse, String... lines) {
        Map<String, Object> data = new LinkedHashMap<>(Map.of("purpose", purpose, "warehouse", warehouse, "items", Arrays.stream(lines).map(StockDocumentsTest::line).toList()));
        if (purpose.equals("Issue")) data.put("reason", "Waste");
        return data;
    }

    private static Map<String, Object> transfer(String from, String to, String... lines) {
        Map<String, Object> data = entry("Transfer", from, lines);
        data.put("target_warehouse", to);
        return data;
    }

    /** {@code item counted unit} */
    private static Map<String, Object> count(String warehouse, String... lines) {
        return Map.of("warehouse", warehouse, "items", Arrays.stream(lines).map(l -> l.split(" "))
                .map(p -> Map.<String, Object>of("item", p[0], "counted_qty", new BigDecimal(p[1]), "unit", p[2])).toList());
    }

    private Document submit(String doctype, Map<String, Object> data) {
        return store.submit(doctype, store.insert(doctype, data, "fixture").name()).orElseThrow();
    }

    private Document enter(Map<String, Object> data) { return submit("StockEntry", data); }

    private Document count(Map<String, Object> data) { return submit("StockCount", data); }

    private void cancel(Document doc) { store.cancel(doc.doctype(), doc.name()).orElseThrow(); }

    private static List<String> refusals(Runnable work) {
        return assertThrows(DocValidationException.class, work::run).messages().stream().map(m -> m.code() + (m.field() == null ? "" : " " + m.field())).toList();
    }

    private static String plain(Object number) {
        BigDecimal n = new BigDecimal(number.toString()).stripTrailingZeros();
        return n.scale() < 0 ? n.setScale(0).toPlainString() : n.toPlainString();
    }

    /** {@code qty value} */
    private void assertStock(String item, String warehouse, String expected) {
        Balance b = stock.balance(item, warehouse);
        assertEquals(expected, plain(b.qty()) + " " + plain(b.value()), item + " in " + warehouse);
    }

    /** What a document posted in the general ledger, oldest first: {@code account amount}, above zero for a debit. */
    private List<String> posted(Document doc) {
        return books.entries(doc.name(), null, 1000).reversed().stream()
                .map(e -> e.get("account") + " " + plain(((BigDecimal) e.get("debit")).subtract((BigDecimal) e.get("credit")))).toList();
    }

    private static List<String> cells(Document doc, String... fields) {
        return doc.rows("items").stream().map(r -> Arrays.stream(fields).map(f -> r.get(f) == null ? "-" : plain(r.get(f))).collect(Collectors.joining(" "))).toList();
    }

    /** Every inventory account is worth what the warehouses on it hold, by the settings as they are now. */
    private void assertBooksEqualStock(String after) {
        Document settings = store.get("InventoryAccounts", "inventory-accounts").orElseThrow();
        Map<String, String> own = settings.rows("warehouses").stream().collect(Collectors.toMap(r -> r.getString("warehouse"), r -> r.getString("inventory_account")));
        Map<String, BigDecimal> expected = new TreeMap<>(Map.of("152", BigDecimal.ZERO, "156", BigDecimal.ZERO));
        for (String warehouse : List.of("W1", "W2", "W3")) {
            for (Balance b : stock.balances(warehouse)) expected.merge(own.getOrDefault(warehouse, settings.getString("inventory_account")), b.value(), BigDecimal::add);
        }
        expected.forEach((account, value) -> assertEquals(plain(value), plain(books.balance(account, null)), "account " + account + " after " + after));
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

    /** Starts {@code second} when {@code first} has done its work, and commits the first only half a second later. */
    private List<String> overlapping(String tenant, Callable<String> first, Callable<String> second) throws Exception {
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch done = new CountDownLatch(1);
            Future<String> one = threads.submit(() -> outcome(tenant, () -> tx.inTenantTx(conn -> {
                try {
                    return first.call();
                } finally {
                    done.countDown();
                    Thread.sleep(500);
                }
            })));
            Future<String> two = threads.submit(() -> {
                done.await();
                return outcome(tenant, second);
            });
            return List.of(one.get(60, TimeUnit.SECONDS), two.get(60, TimeUnit.SECONDS));
        }
    }

    // --- Receipt ---

    @Test
    void twoCartonsOfTwelveLitresAreTwentyFourLitres() {
        cafe("doc-receipt");
        TenantContext.run("doc-receipt", () -> {
            Map<String, Object> data = entry("Receipt", "W1", "MILK 2 CARTON 360000", "BEANS 1.5 KG 200000");
            data.put("supplier_name", "Dairy Co");
            data.put("reference_number", "HD-001");
            Document draft = store.insert("StockEntry", data, "fixture");
            assertEquals(List.of("24 -", "1.5 -"), cells(draft, "stock_qty", "value"));
            assertStock("MILK", "W1", "0 0");
            Document doc = store.submit("StockEntry", draft.name()).orElseThrow();
            assertEquals(List.of("24 720000", "1.5 300000"), cells(doc, "stock_qty", "value"));
            assertStock("MILK", "W1", "24 720000");
            assertEquals("30000", plain(stock.balance("MILK", "W1").lastRate()));
            assertEquals(List.of("1111 -1020000", "152 1020000"), posted(doc));
            assertEquals("1111", doc.getString("counterpart_account"));   // the usual one, written down
            assertEquals("152", doc.getString("inventory_account"));

            cancel(doc);
            assertStock("MILK", "W1", "0 0");
            assertEquals(List.of("1111 -1020000", "152 1020000", "1111 1020000", "152 -1020000"), posted(doc));
        });
    }

    @Test
    void theSuppliersLineIsPostedToTheDong() {
        cafe("doc-exact");
        TenantContext.run("doc-exact", () -> {
            // 1000000 ÷ 12 has no end, and 7 cartons at the rounded rate would be 7000000.0000028 at best
            assertEquals(List.of("84 7000000"), cells(enter(entry("Receipt", "W1", "MILK 7 CARTON 1000000")), "stock_qty", "value"));
            // 700000 sleeves of 50: at 0.000067 a piece the line would lose 5 of its 2333 đồng per thousand
            assertEquals(List.of("35000000 2333333"), cells(enter(entry("Receipt", "W1", "CUPS 700000 SLEEVE 3.333333")), "stock_qty", "value"));
            // A price with fractions, as on an invoice without VAT: 3 × 8333.3333 is 25000
            assertEquals(List.of("3 25000"), cells(enter(entry("Receipt", "W1", "BEANS 3 KG 8333.3333")), "stock_qty", "value"));
            assertEquals("8333.333333", plain(stock.balance("BEANS", "W1").lastRate()));   // a purchase tells the rate
            enter(entry("Receipt", "W1", "BEANS 1 KG 9000"));
            assertEquals("9000", plain(stock.balance("BEANS", "W1").lastRate()));
            assertBooksEqualStock("the receipts");
        });
    }

    @Test
    void aReceiptIntoAShortagePostsWhatTheGoodsReallyCost() {
        cafe("doc-short");
        TenantContext.run("doc-short", () -> {
            enter(entry("Receipt", "W1", "MILK 1 L 30000"));
            Document issue = enter(entry("Issue", "W1", "MILK 3 L"));
            assertEquals(List.of("3 90000"), cells(issue, "stock_qty", "value"));
            assertEquals(List.of("152 -90000", "642 90000"), posted(issue));
            assertStock("MILK", "W1", "-2 -60000");
            // 2 of the 12 settle the shortage, taken for 60000: they cost 2 × 35000
            Document receipt = enter(entry("Receipt", "W1", "MILK 1 CARTON 420000"));
            assertStock("MILK", "W1", "10 350000");
            assertEquals(List.of("1111 -420000", "152 410000", "632 10000"), posted(receipt));
            assertEquals(List.of("12 420000"), cells(receipt, "stock_qty", "value"));
            cancel(receipt);
            assertStock("MILK", "W1", "-2 -60000");
            assertBooksEqualStock("the cancelled receipt");
        });
    }

    // --- Issue and transfer ---

    @Test
    void anIssueGoesToTheChosenExpense() {
        cafe("doc-issue");
        TenantContext.run("doc-issue", () -> {
            enter(entry("Receipt", "W3", "MILK 1 CARTON 360000"));
            Map<String, Object> data = entry("Issue", "W3", "MILK 500 ML", "MILK 1 L");
            data.put("expense_account", "811");
            Document issue = enter(data);
            assertEquals(List.of("0.5 15000", "1 30000"), cells(issue, "stock_qty", "value"));
            assertEquals(List.of("156 -45000", "811 45000"), posted(issue));   // W3 has an account of its own
            assertStock("MILK", "W3", "10.5 315000");
        });
    }

    @Test
    void aTransferPostsOnlyBetweenDifferentAccounts() {
        cafe("doc-move");
        TenantContext.run("doc-move", () -> {
            enter(entry("Receipt", "W1", "MILK 10 L 30000"));
            Document inside = enter(transfer("W1", "W2", "MILK 4 L"));
            assertEquals(List.of("4 120000"), cells(inside, "stock_qty", "value"));
            assertStock("MILK", "W1", "6 180000");
            assertStock("MILK", "W2", "4 120000");
            assertEquals(List.of(), posted(inside));

            Document across = enter(transfer("W1", "W3", "MILK 1 L", "MILK 2 L"));
            assertEquals(List.of("152 -90000", "156 90000"), posted(across));
            assertBooksEqualStock("the transfers");

            cancel(inside);   // posted nothing, so there is nothing to reverse
            assertEquals(List.of(), posted(inside));
            cancel(across);
            assertStock("MILK", "W1", "10 300000");
            assertStock("MILK", "W3", "0 0");
            assertBooksEqualStock("the cancellations");
        });
    }

    @Test
    void aTransferIntoAShortageRevaluesTheOtherWarehouse() {
        cafe("doc-moveshort");
        TenantContext.run("doc-moveshort", () -> {
            enter(entry("Receipt", "W2", "MILK 1 L 10000"));
            enter(entry("Issue", "W2", "MILK 2 L"));   // 1 short, taken for 10000
            enter(entry("Receipt", "W1", "MILK 5 L 30000"));
            Document moved = enter(transfer("W1", "W2", "MILK 3 L"));
            assertStock("MILK", "W2", "2 60000");
            assertEquals(List.of("152 -20000", "632 20000"), posted(moved));
            assertBooksEqualStock("the transfer");
        });
    }

    @Test
    void fieldsOfAnotherPurposeAreRefused() {
        cafe("doc-fields");
        TenantContext.run("doc-fields", () -> {
            String another = "stock.entry.field-of-another-purpose ";
            Map<String, Object> receipt = entry("Receipt", "W1", "MILK 1 L 5");
            receipt.putAll(Map.of("target_warehouse", "W2", "reason", "x", "expense_account", "642"));
            assertEquals(List.of(another + "expense_account", another + "reason", another + "target_warehouse"), refusals(() -> store.insert("StockEntry", receipt, "u")));

            Map<String, Object> issue = entry("Issue", "W1", "MILK 1 L 5");
            issue.putAll(Map.of("target_warehouse", "W2", "supplier_name", "x", "reference_number", "x", "counterpart_account", "1111"));
            assertEquals(List.of(another + "counterpart_account", another + "reference_number", another + "supplier_name", another + "target_warehouse", another + "items[0].unit_cost"),
                    refusals(() -> store.insert("StockEntry", issue, "u")));

            Map<String, Object> transfer = transfer("W1", "W2", "MILK 1 L 5");
            transfer.putAll(Map.of("supplier_name", "x", "reason", "x"));
            assertEquals(List.of(another + "reason", another + "supplier_name", another + "items[0].unit_cost"), refusals(() -> store.insert("StockEntry", transfer, "u")));

            Map<String, Object> unexplained = entry("Issue", "W1", "MILK 1 L");
            unexplained.remove("reason");
            assertEquals(List.of("doctype.field.required reason"), refusals(() -> store.insert("StockEntry", unexplained, "u")));
            assertEquals(List.of("doctype.field.required items[0].unit_cost"), refusals(() -> store.insert("StockEntry", entry("Receipt", "W1", "MILK 1 L"), "u")));
            assertEquals(List.of("doctype.field.required target_warehouse"), refusals(() -> store.insert("StockEntry", entry("Transfer", "W1", "MILK 1 L"), "u")));
            assertEquals(List.of("stock.entry.same-warehouse target_warehouse"), refusals(() -> store.insert("StockEntry", transfer("W1", "W1", "MILK 1 L"), "u")));
            assertEquals(List.of("stock.entry.cost-invalid items[0].unit_cost"), refusals(() -> store.insert("StockEntry", entry("Receipt", "W1", "MILK 1 L -5"), "u")));
        });
    }

    @Test
    void quantitiesFitTheUnitTheyAreIn() {
        cafe("doc-units");
        TenantContext.run("doc-units", () -> {
            assertEquals(List.of("stock.document.qty-not-whole items[0].qty", "stock.document.stock-qty-not-whole items[1].qty", "stock.document.unit-unknown items[2].unit",
                            "stock.item.not-stocked items[3].item", "stock.document.qty-invalid items[4].qty", "stock.document.qty-too-small items[5].qty", "doc.link.not-found items[6].item"),
                    refusals(() -> store.insert("StockEntry", entry("Issue", "W1", "MILK 0.5 CARTON", "CUPS 0.01 KG", "BEANS 1 L", "LATTE 1 PC", "MILK 0 L", "MILK 0.0001 ML", "TEA 1 L"), "u")));
            assertEquals(List.of("0.35"), cells(store.insert("StockEntry", entry("Issue", "W1", "BEANS 0.35 KG"), "u"), "stock_qty"));
            assertEquals(List.of("stock.document.date-invalid posting_date"), refusals(() -> {
                Map<String, Object> data = entry("Issue", "W1", "MILK 1 L");
                data.put("posting_date", "31/12/2026");
                store.insert("StockEntry", data, "u");
            }));
        });
    }

    // --- Count ---

    @Test
    void aCountPostsTheDifference() {
        cafe("doc-count");
        TenantContext.run("doc-count", () -> {
            enter(entry("Receipt", "W1", "MILK 24 L 30000", "BEANS 3 KG 200000", "CUPS 100 PC 500"));
            Document draft = store.insert("StockCount", count("W1", "MILK 1500 ML", "BEANS 3.5 KG", "CUPS 2 SLEEVE"), "u");
            assertEquals(List.of("24 -22.5 -", "3 0.5 -", "100 0 -"), cells(draft, "expected_qty", "difference", "value"));
            enter(entry("Issue", "W1", "MILK 4 L"));
            assertEquals(List.of("20 -18.5 -"), cells(store.update("StockCount", draft.name(), Map.of("items", draft.rows("items").subList(0, 1).stream().map(Document.Row::data).toList())).orElseThrow(),
                    "expected_qty", "difference", "value"));

            Document doc = count(count("W1", "MILK 1500 ML", "BEANS 3.5 KG", "CUPS 2 SLEEVE"));
            assertEquals(List.of("20 -18.5 -555000", "3 0.5 100000", "100 0 0"), cells(doc, "expected_qty", "difference", "value"));
            assertStock("MILK", "W1", "1.5 45000");
            assertStock("BEANS", "W1", "3.5 700000");
            assertEquals(List.of("1381 555000", "152 -455000", "3381 -100000"), posted(doc));
            assertBooksEqualStock("the count");
            cancel(doc);
            assertStock("MILK", "W1", "20 600000");
            assertStock("BEANS", "W1", "3 600000");
            assertBooksEqualStock("the cancelled count");
            assertEquals(List.of("stock.count.item-repeated items[1].item"), refusals(() -> store.insert("StockCount", count("W1", "MILK 1 L", "MILK 1 CARTON"), "u")));
            assertEquals(List.of("stock.document.count-invalid items[0].counted_qty"), refusals(() -> store.insert("StockCount", count("W1", "MILK -1 L"), "u")));
        });
    }

    @Test
    void aCountThatFindsWhatShouldBeTherePostsNothingAndCanBeCancelled() {
        cafe("doc-right");
        TenantContext.run("doc-right", () -> {
            enter(entry("Receipt", "W1", "MILK 24 L 30000"));
            Document doc = count(count("W1", "MILK 2 CARTON", "BEANS 0 KG"));   // beans never were in W1
            assertEquals(List.of("24 0 0", "0 0 0"), cells(doc, "expected_qty", "difference", "value"));
            assertEquals(List.of(), posted(doc));
            assertEquals(List.of(), stock.entries(doc.name(), null, null, 10));
            assertEquals(List.of("MILK"), stock.balances("W1").stream().map(Balance::item).toList());
            cancel(doc);
            assertStock("MILK", "W1", "24 720000");
            assertEquals(List.of(), posted(doc));
        });
    }

    @Test
    void countingUpFromBelowZeroMakesNoValueOutOfNothing() {
        cafe("doc-below");
        TenantContext.run("doc-below", () -> {
            enter(entry("Receipt", "W1", "MILK 1 L 30000"));
            enter(entry("Issue", "W1", "MILK 3 L"));
            assertStock("MILK", "W1", "-2 -60000");
            Document zero = count(count("W1", "MILK 0 L"));
            assertEquals(List.of("-2 2 60000"), cells(zero, "expected_qty", "difference", "value"));   // what was charged for goods that never were short
            assertStock("MILK", "W1", "0 0");
            cancel(zero);
            assertStock("MILK", "W1", "-2 -60000");
            Document five = count(count("W1", "MILK 5 L"));
            assertEquals(List.of("-2 7 210000"), cells(five, "expected_qty", "difference", "value"));
            assertStock("MILK", "W1", "5 150000");
            // Nobody knows what beans cost: what is found is worth nothing
            enter(entry("Issue", "W1", "BEANS 1 KG"));
            assertEquals(List.of("-1 3 0"), cells(count(count("W1", "BEANS 2 KG")), "expected_qty", "difference", "value"));
            assertStock("BEANS", "W1", "2 0");
            assertBooksEqualStock("the counts");
        });
    }

    @Test
    void aSaleDuringACountIsNotLost() throws Exception {
        cafe("doc-race");
        TenantContext.run("doc-race", () -> enter(entry("Receipt", "W1", "MILK 24 L 30000")));
        String draft = TenantContext.call("doc-race", () -> store.insert("StockCount", count("W1", "MILK 20 L"), "u").name());
        // The draft expects 24. A sale of 3 is still open when the count is submitted: 21 are there, 20 were counted
        assertEquals(List.of("sold", "21 -1 -30000"), overlapping("doc-race",
                () -> { stock.post("Sale", "S1", LocalDate.now(), List.of(Movement.issued("1", "MILK", "W1", new BigDecimal(3), "L"))); return "sold"; },
                () -> cells(store.submit("StockCount", draft).orElseThrow(), "expected_qty", "difference", "value").getFirst()));
        TenantContext.run("doc-race", () -> assertStock("MILK", "W1", "20 600000"));
    }

    // --- Accounts ---

    @Test
    void theAccountsAreCheckedAndThereIsOneSetOfThem() {
        cafe("doc-accounts");
        TenantContext.run("doc-accounts", () -> {
            assertThrows(RuntimeException.class, () -> store.insert("InventoryAccounts", accounts(), "u"));
            String name = "inventory-accounts";
            assertEquals(List.of("stock.accounts.not-an-asset inventory_account"), refusals(() -> store.update("InventoryAccounts", name, Map.of("inventory_account", "331"))));
            assertEquals(List.of("stock.accounts.inventory-elsewhere cost_of_goods_sold"), refusals(() -> store.update("InventoryAccounts", name, Map.of("cost_of_goods_sold", "156"))));
            assertEquals(List.of("stock.accounts.warehouse-repeated warehouses[1].warehouse"),
                    refusals(() -> store.update("InventoryAccounts", name, Map.of("warehouses", List.of(at("W3", "156"), at("W3", "152"))))));
            assertEquals(List.of("doc.link.not-found count_surplus"), refusals(() -> store.update("InventoryAccounts", name, Map.of("count_surplus", "999"))));

            // The value would leave the inventory account through the same account it came in by
            for (String inventory : List.of("152", "156")) {
                Map<String, Object> data = entry("Receipt", "W1", "MILK 1 L 5");
                data.put("counterpart_account", inventory);
                assertEquals(List.of("stock.accounts.inventory-elsewhere counterpart_account"), refusals(() -> enter(data)));
            }
            assertStock("MILK", "W1", "0 0");
        });
    }

    @Test
    void withoutAccountsNothingIsSubmitted() {
        TenantContext.run("doc-none", () -> {
            store.insert("UoM", Map.of("code", "L", "title", "L"), "u");
            store.insert("ItemGroup", Map.of("code", "G", "title", "G"), "u");
            item("MILK", "L", true);
            store.insert("Warehouse", Map.of("code", "W1", "title", "W1"), "u");
            assertEquals(List.of("stock.accounts.missing"), refusals(() -> enter(entry("Receipt", "W1", "MILK 1 L 5"))));
            assertEquals(List.of("stock.accounts.missing"), refusals(() -> count(count("W1", "MILK 1 L"))));
            assertStock("MILK", "W1", "0 0");
        });
    }

    @Test
    void aWarehouseWithStockKeepsItsInventoryAccount() {
        cafe("doc-keep");
        TenantContext.run("doc-keep", () -> {
            String name = "inventory-accounts";
            Document receipt = enter(entry("Receipt", "W3", "MILK 2 L 30000"));
            assertEquals(List.of("stock.accounts.warehouse-in-stock warehouses"), refusals(() -> store.update("InventoryAccounts", name, Map.of("warehouses", List.of()))));
            assertEquals(List.of("stock.accounts.warehouse-in-stock warehouses"), refusals(() -> store.update("InventoryAccounts", name, Map.of("warehouses", List.of(at("W3", "152"))))));
            store.update("InventoryAccounts", name, Map.of("inventory_account", "1381", "count_shortage", "811")).orElseThrow();   // W1 and W2 are empty
            store.update("InventoryAccounts", name, Map.of("inventory_account", "152")).orElseThrow();
            enter(entry("Receipt", "W1", "MILK 1 L 30000"));
            assertEquals(List.of("stock.accounts.warehouse-in-stock inventory_account"), refusals(() -> store.update("InventoryAccounts", name, Map.of("inventory_account", "1381", "count_shortage", "811"))));

            // Empty, W3 may change; what comes back from before the change is on its account of today
            enter(entry("Issue", "W3", "MILK 2 L"));
            store.update("InventoryAccounts", name, Map.of("warehouses", List.of())).orElseThrow();
            cancel(receipt);
            assertStock("MILK", "W3", "-2 -60000");
            assertBooksEqualStock("cancelling a receipt from before the change");
            assertEquals("0", plain(books.balance("156", null)));
        });
    }

    @Test
    void anAccountAndAPostingCannotChangeTogether() throws Exception {
        cafe("doc-swap");
        Callable<String> change = () -> { store.update("InventoryAccounts", "inventory-accounts", Map.of("warehouses", List.of())).orElseThrow(); return "changed"; };
        Callable<String> receive = () -> enter(entry("Receipt", "W3", "MILK 1 L 30000")).getString("inventory_account");
        // Before the change is saved a receipt waits, and then takes the new account
        assertEquals(List.of("changed", "152"), overlapping("doc-swap", change, receive));
        TenantContext.run("doc-swap", () -> {
            enter(entry("Issue", "W3", "MILK 1 L"));
            store.update("InventoryAccounts", "inventory-accounts", Map.of("warehouses", List.of(at("W3", "156")))).orElseThrow();
        });
        // While a receipt is open the change waits, and then finds the stock
        assertEquals(List.of("156", "stock.accounts.warehouse-in-stock"), overlapping("doc-swap", receive, change));
        TenantContext.run("doc-swap", () -> assertBooksEqualStock("both"));
    }

    // --- All of it ---

    /** Random documents, cancellations and changes of an empty warehouse's account: after every one the accounts hold what the stock is worth. */
    @Test
    void theInventoryAccountsEqualTheStockAfterEveryDocument() {
        cafe("doc-random");
        TenantContext.run("doc-random", () -> {
            Random random = new Random(20261224);
            Map<String, List<String>> units = Map.of("MILK", List.of("L", "CARTON", "ML"), "BEANS", List.of("KG"));
            List<Document> open = new ArrayList<>();
            Set<String> seen = new TreeSet<>();
            for (int i = 0; i < 150; i++) {
                String after = i + ": ";
                if (i % 10 == 9 && stock.warehousesInStock().contains("W3")) {   // give the account of W3 a chance to change
                    List<Balance> left = stock.balances("W3").stream().filter(b -> b.qty().signum() != 0).toList();
                    open.add(count(count("W3", left.stream().map(b -> b.item() + " 0 " + units.get(b.item()).getFirst()).toArray(String[]::new))));
                    boolean own = random.nextBoolean();
                    store.update("InventoryAccounts", "inventory-accounts", Map.of("warehouses", own ? List.of(at("W3", "156")) : List.of())).orElseThrow();
                    after += "count to zero and change of account";
                    seen.add(own ? "own account" : "shared account");
                } else if (!open.isEmpty() && random.nextInt(4) == 0) {
                    Document doc = open.remove(random.nextInt(open.size()));
                    cancel(doc);
                    after += "cancelling " + doc.name();
                    seen.add("cancelled " + doc.doctype());
                } else {
                    String warehouse = "W" + random.nextInt(1, 4);
                    String other = "W" + (warehouse.charAt(1) - '0') % 3;
                    if (other.equals("W0")) other = "W3";
                    if (other.equals(warehouse)) other = warehouse.equals("W1") ? "W2" : "W1";
                    int kind = random.nextInt(6);
                    List<String> lines = new ArrayList<>();
                    for (String item : random.nextBoolean() ? List.of("MILK", "BEANS") : List.of("MILK")) {
                        String unit = units.get(item).get(random.nextInt(units.get(item).size()));
                        String qty = switch (unit) {
                            case "CARTON" -> "" + random.nextInt(1, 4);
                            case "ML" -> "" + random.nextInt(1, 9000);
                            default -> BigDecimal.valueOf(random.nextInt(1, 20_000), 3).toPlainString();
                        };
                        lines.add(item + " " + qty + " " + unit + (kind < 2 ? " " + BigDecimal.valueOf(random.nextInt(100_000_000), 3).toPlainString() : ""));
                    }
                    String[] rows = lines.toArray(String[]::new);
                    Document doc = switch (kind) {
                        case 0, 1 -> enter(entry("Receipt", warehouse, rows));
                        case 2 -> enter(transfer(warehouse, other, rows));
                        case 3 -> count(count(warehouse, rows));
                        default -> enter(entry("Issue", warehouse, rows));
                    };
                    open.add(doc);
                    after += doc.name() + " " + doc.data();
                    seen.add(doc.doctype().equals("StockCount") ? "count" : doc.getString("purpose"));
                }
                assertBooksEqualStock(after);
            }
            assertEquals(Set.of("Receipt", "Issue", "Transfer", "count", "cancelled StockEntry", "cancelled StockCount", "own account", "shared account"), seen);
            List<Map<String, Object>> stored = stock.balancePage(null, null, null, 100).rows();
            stock.rebuildBalances();
            assertEquals(stored, stock.balancePage(null, null, null, 100).rows());
        });
    }

    @Test
    void fiveHundredRowsAreOneCount() {
        cafe("doc-large");
        TenantContext.run("doc-large", () -> {
            List<String> codes = IntStream.range(0, 500).mapToObj(i -> "I" + i).toList();
            codes.forEach(code -> item(code, "L", true));
            Document receipt = enter(entry("Receipt", "W1", codes.stream().map(c -> c + " 10 L 1000").toArray(String[]::new)));
            assertEquals(List.of("1111 -5000000", "152 5000000"), posted(receipt));
            Document count = count(count("W1", codes.stream().map(c -> c + " 9 L").toArray(String[]::new)));
            assertEquals(List.of("1381 500000", "152 -500000"), posted(count));
            cancel(count);
            cancel(receipt);
            assertEquals(List.of(), stock.warehousesInStock());
            assertBooksEqualStock("cancelling both");
        });
    }

    // --- Who may ---

    private static RequestSpecification in(String tenant) {
        return given().header("X-Astra-Tenant", tenant).contentType("application/json");
    }

    private static ValidatableResponse mcp(String tenant, String tool, String arguments) {
        return in(tenant).header("Accept", "application/json, text/event-stream")
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}")
                .post("/mcp").then().statusCode(200);
    }

    private static final String RECEIPT = "{\"purpose\":\"Receipt\",\"warehouse\":\"W1\",\"items\":[{\"item\":\"MILK\",\"qty\":2,\"unit\":\"CARTON\",\"unit_cost\":360000}]}";
    private static final String COUNT = "{\"warehouse\":\"W1\",\"items\":[{\"item\":\"MILK\",\"counted_qty\":20,\"unit\":\"L\"}]}";

    private static String create(String tenant, String doctype, String body, String key, String replay) {
        return in(tenant).header("Idempotency-Key", key).body(body).post("/api/doc/" + doctype + "?submit=true").then().statusCode(replay == null ? 201 : 200)
                .header("Idempotent-Replay", replay).body("docstatus", equalTo(1)).extract().path("name");
    }

    @Test
    @TestSecurity(user = "u-manager", roles = "/tenants/doc-manager/store-manager")
    void aStoreManagerSubmitsInOneRequestThatMayBeRepeated() {
        cafe("doc-manager");
        String receipt = create("doc-manager", "StockEntry", RECEIPT, "k1", null);
        assertEquals(receipt, create("doc-manager", "StockEntry", RECEIPT, "k1", "true"));
        String count = create("doc-manager", "StockCount", COUNT, "k2", null);
        assertEquals(count, create("doc-manager", "StockCount", COUNT, "k2", "true"));
        TenantContext.run("doc-manager", () -> assertStock("MILK", "W1", "20 600000"));
        in("doc-manager").post("/api/doc/StockCount/" + count + "/cancel").then().statusCode(200).body("docstatus", equalTo(2));
        in("doc-manager").post("/api/doc/StockEntry/" + receipt + "/cancel").then().statusCode(200).body("docstatus", equalTo(2));
        TenantContext.run("doc-manager", () -> assertStock("MILK", "W1", "0 0"));
        in("doc-manager").get("/api/doc/InventoryAccounts").then().statusCode(403);
        // A refusal in the reader's language, with the purposes named in it
        in("doc-manager").header("Accept-Language", "vi").body(RECEIPT.replace("\"items\"", "\"reason\":\"x\",\"items\"")).post("/api/doc/StockEntry").then().statusCode(422)
                .body("errors[0]", equalTo("trường 'reason' dành cho phiếu xuất kho, không dùng cho phiếu nhập kho; hãy để trống"));
    }

    @Test
    @TestSecurity(user = "u-accountant", roles = "/tenants/doc-accountant/accountant")
    void anAccountantReadsTheDocumentsAndSetsTheAccounts() {
        cafe("doc-accountant");
        String name = TenantContext.call("doc-accountant", () -> enter(entry("Receipt", "W1", "MILK 1 L 5")).name());
        in("doc-accountant").get("/api/doc/StockEntry/" + name).then().statusCode(200).body("data.items[0].value", equalTo(5));
        in("doc-accountant").get("/api/doc/StockCount").then().statusCode(200);
        in("doc-accountant").body(RECEIPT).post("/api/doc/StockEntry").then().statusCode(403);
        in("doc-accountant").body(COUNT).post("/api/doc/StockCount").then().statusCode(403);
        in("doc-accountant").post("/api/doc/StockEntry/" + name + "/cancel").then().statusCode(403);
        in("doc-accountant").body("{\"issue_expense\":\"811\"}").put("/api/doc/InventoryAccounts/inventory-accounts").then().statusCode(200);
    }

    private void assertSeesNothing(String tenant) {
        cafe(tenant);
        String entry = TenantContext.call(tenant, () -> enter(entry("Receipt", "W1", "MILK 1 L 98765")).name());
        String count = TenantContext.call(tenant, () -> count(count("W1", "MILK 0 L")).name());
        Map<String, String> documents = new HashMap<>(Map.of("StockEntry", entry, "StockCount", count, "InventoryAccounts", "inventory-accounts"));
        documents.forEach((doctype, name) -> {
            in(tenant).get("/api/doc/" + doctype).then().statusCode(403);
            in(tenant).get("/api/doc/" + doctype + "/" + name).then().statusCode(403);
            in(tenant).body(doctype.equals("StockCount") ? COUNT : RECEIPT).post("/api/doc/" + doctype).then().statusCode(403);
            mcp(tenant, "list_doctypes", "{}").body("result.structuredContent.items.name", not(hasItem(doctype)));
            for (String answer : List.of(mcp(tenant, "search_documents", "{\"doctype\":\"" + doctype + "\"}").body("result.isError", equalTo(true)).extract().asString(),
                    mcp(tenant, "get_document", "{\"doctype\":\"" + doctype + "\",\"name\":\"" + name + "\"}").body("result.isError", equalTo(true)).extract().asString())) {
                assertTrue(!answer.contains("98765"), answer);
            }
        });
        for (String action : List.of("submit", "cancel")) in(tenant).post("/api/doc/StockEntry/" + entry + "/" + action).then().statusCode(403);
        in(tenant).get("/api/stock/balances").then().statusCode(403);
    }

    @Test
    @TestSecurity(user = "u-cashier", roles = "/tenants/doc-cashier/cashier")
    void aCashierSeesNoCosts() { assertSeesNothing("doc-cashier"); }

    @Test
    @TestSecurity(user = "u-bot", roles = "/tenants/doc-bot/release-bot")
    void theAgentsTokenSeesNoCosts() { assertSeesNothing("doc-bot"); }

    @Test
    void twoTenantsKeepTheirOwnStockAndAccounts() {
        cafe("doc-one");
        cafe("doc-two");
        String name = TenantContext.call("doc-one", () -> enter(entry("Receipt", "W3", "MILK 1 L 30000")).name());
        TenantContext.run("doc-two", () -> {
            assertTrue(store.get("StockEntry", name).isEmpty());
            assertStock("MILK", "W3", "0 0");
            assertEquals("0", plain(books.balance("156", null)));
            assertEquals(List.of(), stock.warehousesInStock());
            store.update("InventoryAccounts", "inventory-accounts", Map.of("warehouses", List.of())).orElseThrow();   // the stock in W3 is the other tenant's
            assertEquals("152", enter(entry("Receipt", "W3", "MILK 1 L 10000")).getString("inventory_account"));
            assertNull(stock.balance("BEANS", "W3").lastRate());
        });
        TenantContext.run("doc-one", () -> {
            assertStock("MILK", "W3", "1 30000");
            assertBooksEqualStock("the other tenant's receipt");
        });
    }
}
