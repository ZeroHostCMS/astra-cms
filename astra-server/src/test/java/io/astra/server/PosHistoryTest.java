package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.Document;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a till asks for every day costs the same after months of sales. The measure is the rows that PostgreSQL reads by its
 * own count, not the time.
 */
@QuarkusTest
class PosHistoryTest {

    private static final String AN = "u-an";
    private static final String BINH = "u-binh";

    /** Shifts of 20 sales each, before today, in turns on K1 and K2 and by two cashiers. */
    private static final int OLD_SHIFTS = 500;

    /** More rows than any of it needs. The largest reads 61: closing a shift of ten sales, or 50 receipts to a page. */
    private static final int MOST = 100;

    @Inject DocumentStore store;
    @Inject TenantTransactions tx;
    @Inject BusinessClock clock;

    /** Ends a transaction without keeping what it did, and carries out what it read. */
    private static final class Read extends RuntimeException {
        private final Map<String, Long> tables;

        private Read(Map<String, Long> tables) {
            super(null, null, false, false);
            this.tables = tables;
        }
    }

    /**
     * Rows read by {@code work} in each table, whose changes are taken back.
     *
     * @param rebuilt a field whose index is made anew first, or null. Of two indexes that seem equally good PostgreSQL takes
     *                one by their age, so work that asks for two fields at once is only safe if it is with either of them new.
     */
    private Map<String, Long> read(String tenant, String rebuilt, Runnable work) {
        try {
            TenantContext.run(tenant, () -> tx.inTenantTx(conn -> {
                if (rebuilt != null) rebuild(conn, rebuilt);
                Map<String, Long> before = counted(conn);   // what earlier transactions of this connection read may still be among it
                try {
                    work.run();
                } catch (LocalizedException refused) {
                    // An answer as well, such as that the price book has not changed
                }
                Map<String, Long> tables = counted(conn);
                before.forEach((table, rows) -> tables.merge(table, -rows, Long::sum));
                tables.values().removeIf(rows -> rows == 0);
                throw new Read(tables);
            }));
            throw new IllegalStateException();
        } catch (Read read) {
            return read.tables;
        }
    }

    private static void rebuild(Connection conn, String field) throws SQLException {
        String index = "astra_doc_pf_" + field;
        String definition;
        try (Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT pg_get_indexdef('" + index + "'::regclass)")) {
                rs.next();
                definition = rs.getString(1);
            }
            st.execute("DROP INDEX " + index);
            st.execute(definition);
        }
    }

    /** Rows that this transaction has read in each table, perhaps with some that the connection read before it: only a difference tells. */
    static Map<String, Long> counted(Connection conn) throws SQLException {
        Map<String, Long> tables = new TreeMap<>();
        try (ResultSet rs = conn.createStatement().executeQuery("SELECT regexp_replace(relname, '_\\d{4}_\\d{2}$|_default$', ''), sum(seq_tup_read + coalesce(idx_tup_fetch, 0)) "
                + "FROM pg_stat_xact_user_tables WHERE relname LIKE 'astra\\_%' GROUP BY 1")) {
            while (rs.next()) tables.put(rs.getString(1), rs.getLong(2));
        }
        return tables;
    }

    private void shop() {
        store.insert("UoM", Map.of("code", "PC", "title", "Piece"), "fixture");
        store.insert("ItemGroup", Map.of("code", "G", "title", "Group"), "fixture");
        store.insert("Company", Map.of("legal_name", "Shop", "tax_code", "0100000000", "address", "x", "tax_method", "Deduction"), "fixture");
        store.insert("TaxCategory", Map.of("code", "VAT8", "receipt_label", "VAT", "rate_percent", 8), "fixture");
        store.insert("Item", Map.of("code", "WATER", "title", "Water", "group", "G", "stock_unit", "PC", "stocked", true, "sellable", true, "sale_price", 10_000, "tax_category", "VAT8"), "fixture");
        for (String a : List.of("152 Asset", "1111 Asset", "1121 Asset", "5111 Income", "33311 Liability", "1381 Asset", "3381 Liability", "632 Expense", "642 Expense", "331 Liability")) {
            store.insert("Account", Map.of("account_number", a.split(" ")[0], "account_name", a, "root_type", a.split(" ")[1]), "fixture");
        }
        store.insert("Warehouse", Map.of("code", "W1", "title", "W1"), "fixture");
        store.insert("Store", Map.of("code", "S1", "title", "S1", "address", "x"), "fixture");
        store.insert("InventoryAccounts", Map.of("inventory_account", "152", "cost_of_goods_sold", "632", "receipt_counterpart", "331", "issue_expense", "642",
                "count_shortage", "1381", "count_surplus", "3381"), "fixture");
        store.insert("PosAccounts", Map.of("cash", "1111", "bank", "1121", "revenue", "5111", "vat_payable", "33311", "cash_shortage", "1381", "cash_surplus", "3381",
                "difference_limit", 5000), "fixture");
        for (String k : List.of("K1", "K2")) {
            store.insert("PosRegister", Map.of("receipt_prefix", k, "title", k, "store", "S1", "warehouse", "W1", "device", k), "fixture");
        }
        store.insert("PosBankAccount", Map.of("bank_bin", "970436", "account_number", "1", "holder", "SHOP"), "fixture");
        store.submit("StockEntry", store.insert("StockEntry", Map.of("purpose", "Receipt", "warehouse", "W1",
                "items", List.of(Map.of("item", "WATER", "qty", 1_000_000, "unit", "PC", "unit_cost", 4_000))), "fixture").name()).orElseThrow();
    }

    private static String id() {
        UUID random = UUID.randomUUID();
        return new UUID(System.currentTimeMillis() << 16 | 0x7000 | random.getMostSignificantBits() & 0xfff, random.getLeastSignificantBits()).toString();
    }

    private Map<String, Object> opening(String register) { return Map.of("register", register, "device", register, "opening_cash", 0); }

    private Map<String, Object> receipt(String register, String shift, int number) {
        return new LinkedHashMap<>(Map.of("receipt_id", id(), "shift", shift, "device_time", clock.now().toOffsetDateTime().toString(), "price_book", "none",
                "receipt_number", number(register, number)));
    }

    private String number(String register, int number) { return "%s-%s-%04d".formatted(register, clock.today().format(DateTimeFormatter.ofPattern("yyMMdd")), number); }

    private Map<String, Object> sale(String register, String shift, int number) {
        Map<String, Object> r = receipt(register, shift, number);
        r.putAll(Map.of("total", 10_000, "payments", List.of(Map.of("method", "Cash", "amount", 10_000)),
                "lines", List.of(Map.of("item", "WATER", "quantity", 1, "unit_price", 10_000, "discount", 0, "net", 10_000, "tax_rate", 8, "tax", 741))));
        return r;
    }

    private Map<String, Object> back(String shift, int number, Document original, boolean paid) {
        Map<String, Object> r = receipt("K1", shift, number);
        r.putAll(Map.of("kind", "Return", "original", original.name(), "lines", List.of(Map.of("item", "WATER", "original_line", original.rows("lines").getFirst().id(), "quantity", 1)),
                "payments", paid ? List.of(Map.of("method", "Cash", "amount", 10_000)) : List.of()));
        return r;
    }

    private void send(Map<String, Object> receipt, String cashier) {
        store.create("PosSale", receipt, cashier, null, true, receipt.get("receipt_id").toString(), d -> true);
    }

    /** Old shifts with their sales, costs, keys and rows in both ledgers, written past every rule of the app and dated in the past. */
    private void addHistory(String tenant) {
        String day = "(current_date - 2 - d / 6)";
        String at = day + " + interval '10 hours' + n * interval '1 minute'";
        String shifts = " FROM generate_series(1, " + OLD_SHIFTS + ") d, generate_series(0, 0) n";
        String sales = " FROM generate_series(1, " + OLD_SHIFTS + ") d, generate_series(1, 20) n";
        String register = "'K' || (1 + d % 2)";
        String owner = "CASE WHEN d % 4 < 2 THEN '" + AN + "' ELSE '" + BINH + "' END";
        String printed = register + " || to_char(" + day + ", '-YYMMDD-') || lpad((d % 6 * 20 + n)::text, 4, '0')";
        tx.inTenantTx(conn -> {
            try (Statement st = conn.createStatement()) {
                st.execute("SELECT astra_stock_ledger_ensure_partition((current_date - m * 28)::date), astra_ledger_ensure_partition((current_date - m * 28)::date) FROM generate_series(0, 2 + " + OLD_SHIFTS + " / 6 / 28) m");
                String documents = "INSERT INTO astra_doc (tenant_id, doctype, name, docstatus, owner, created_at, modified_at, data) SELECT '" + tenant + "', ";
                st.execute(documents + "'PosShift', 'OS' || d, 1, " + owner + ", " + at + ", " + at + ", " + sample("PosShift")
                        + " || jsonb_build_object('register', " + register + ", 'business_date', " + day + "::text, 'cashier', " + owner + ")" + shifts);
                st.execute(documents + "'PosSale', 'OP' || d || '-' || n, 1, " + owner + ", " + at + ", " + at + ", " + sample("PosSale")
                        + " || jsonb_build_object('shift', 'OS' || d, 'register', " + register + ", 'business_date', " + day + "::text, 'cashier', " + owner
                        + ", 'receipt_id', 'OP' || d || '-' || n, 'receipt_number', " + printed + ", 'printed_number', " + printed + ")"
                        + " || CASE WHEN n = 20 THEN jsonb_build_object('kind', 'Return', 'original', 'OP' || d || '-1') ELSE '{}' END" + sales);
                st.execute(documents + "'PosSaleCost', " + printed + ", 0, " + owner + ", " + at + ", " + at + ", " + sample("PosSaleCost")
                        + " || jsonb_build_object('shift', 'OS' || d, 'sale', 'OP' || d || '-' || n, 'receipt_number', " + printed + ")" + sales);
                st.execute("INSERT INTO astra_idempotency (tenant_id, doctype, key, request_hash, document_name, created_at) SELECT '" + tenant + "', 'PosSale', 'OP' || d || '-' || n, '\\x00', 'OP' || d || '-' || n, " + at + sales);
                st.execute("INSERT INTO astra_stock_voucher_row SELECT '" + tenant + "', 'PosSale', 'OP' || d || '-' || n, 'r', 'Movement'" + sales);
                st.execute("INSERT INTO astra_stock_ledger (tenant_id, posting_date, item, warehouse, kind, qty, rate, value, balance_qty, balance_value, voucher_type, voucher_no, voucher_row, posted_by) "
                        + "SELECT '" + tenant + "', " + day + ", 'WATER', 'W1', 'Movement', -1, 4000, -4000, 1, 4000, 'PosSale', 'OP' || d || '-' || n, 'r', 'u'" + sales);
                st.execute("INSERT INTO astra_ledger (tenant_id, posting_date, account, debit, credit, voucher_type, voucher_no, posted_by) "
                        + "SELECT '" + tenant + "', " + day + ", CASE WHEN n % 2 = 0 THEN '1111' ELSE '5111' END, (n + 1) % 2, n % 2, 'PosShift', 'OS' || d, 'u' FROM generate_series(1, " + OLD_SHIFTS + ") d, generate_series(1, 6) n");
            }
            return null;
        });
    }

    private static String sample(String doctype) { return "(SELECT data FROM astra_doc WHERE doctype = '" + doctype + "' ORDER BY created_at LIMIT 1)"; }

    private void analyze() {
        tx.inTenantTx(conn -> {
            for (String table : List.of("astra_doc", "astra_idempotency", "astra_stock_ledger", "astra_stock_voucher_row", "astra_stock_balance", "astra_ledger")) conn.createStatement().execute("ANALYZE " + table);
            return null;
        });
    }

    @Test
    void whatATillDoesEveryDayDoesNotReadTheHistory() {
        String t = "history";
        Map<String, Runnable> calls = new LinkedHashMap<>();
        TenantContext.run(t, () -> {
            shop();
            String closed = store.insert("PosShift", opening("K2"), BINH).name();   // earlier today
            for (int i = 1; i <= 10; i++) send(sale("K2", closed, i), BINH);
            store.update("PosShift", closed, Map.of("counted_cash", 100_000));
            store.submit("PosShift", closed).orElseThrow();
            String open = store.insert("PosShift", opening("K1"), AN).name();
            List<Map<String, Object>> sold = new ArrayList<>();
            for (int i = 1; i <= 10; i++) {
                sold.add(sale("K1", open, i));
                send(sold.getLast(), AN);
            }
            Document first = store.get("PosSale", sold.getFirst().get("receipt_id").toString()).orElseThrow();
            Optional<String> an = Optional.of(AN);
            Optional<String> all = Optional.empty();
            calls.put("open a shift", () -> store.insert("PosShift", opening("K2"), BINH));
            calls.put("price book", () -> store.insert("PosPriceBook", Map.of(), AN));
            calls.put("sale", () -> send(sale("K1", open, 11), AN));
            calls.put("sale, repeated", () -> send(sold.getFirst(), AN));
            calls.put("late sale", () -> {
                Map<String, Object> late = sale("K2", closed, 11);
                late.put("late", true);
                send(late, BINH);
            });
            calls.put("return, preview", () -> store.insert("PosSale", back(open, 12, first, false), AN));
            calls.put("return", () -> send(back(open, 12, first, true), AN));
            calls.put("count", () -> store.update("PosShift", open, Map.of("counted_cash", 100_000)));
            calls.put("count and close", () -> {
                store.update("PosShift", open, Map.of("counted_cash", 100_000));
                store.submit("PosShift", open).orElseThrow();
            });
            calls.put("list: open shift of a register", () -> store.page("PosShift", Map.of("open_register", "K1"), 1, 0, null, an));
            calls.put("list: open shift, none", () -> store.page("PosShift", Map.of("open_register", "K2"), 1, 0, null, an));
            calls.put("list: open shift, none, manager", () -> store.page("PosShift", Map.of("open_register", "K2"), 1, 0, null, all));
            calls.put("list: sales of a shift, cashier", () -> store.page("PosSale", Map.of("shift", open, "docstatus", "1"), 200, 0, null, an));
            calls.put("list: sales of a shift, manager", () -> store.page("PosSale", Map.of("shift", open, "docstatus", "1"), 200, 0, null, all));
            calls.put("list: latest receipts, cashier", () -> store.page("PosSale", Map.of("docstatus", "1"), 50, 0, null, an));
            calls.put("list: latest receipts, manager", () -> store.page("PosSale", Map.of("docstatus", "1"), 50, 0, null, all));
            calls.put("list: printed number, cashier", () -> store.page("PosSale", Map.of("printed_number", number("K1", 1), "docstatus", "1"), 50, 0, null, an));
            calls.put("list: printed number, manager", () -> store.page("PosSale", Map.of("printed_number", number("K1", 1), "docstatus", "1"), 50, 0, null, all));
            calls.put("list: number nobody has, cashier", () -> store.page("PosSale", Map.of("printed_number", "K1-9", "docstatus", "1"), 50, 0, null, an));
            calls.put("list: registers", () -> store.page("PosRegister", Map.of("active", "true"), 200, 0, null, all));
            calls.put("list: bank accounts", () -> store.page("PosBankAccount", Map.of("active", "true"), 200, 0, null, all));
        });
        TenantContext.run(t, () -> addHistory(t));
        List<String> table = new ArrayList<>();
        List<String> tooMany = new ArrayList<>();
        // PostgreSQL's statistics are as old as its last ANALYZE; what it does by itself comes some time after many changes
        TenantContext.run(t, this::analyze);
        calls.forEach((name, call) -> {
            List<String> rebuilds = new ArrayList<>(Arrays.asList((String) null));
            if (name.equals("open a shift")) rebuilds.addAll(List.of("register", "business_date", "shift", "open_register"));
            for (String rebuilt : rebuilds) {
                Map<String, Long> read = read(t, rebuilt, call);
                for (int i = 0; i < 6 && rebuilt == null; i++) read = read(t, null, call);   // by now one plan may serve all values
                read.remove("astra_stock_balance");   // one row for each item and warehouse, however much was sold
                table.add(name + (rebuilt == null ? "" : ", index of " + rebuilt + " new") + ": " + total(read) + " " + read);
                if (total(read) > MOST) tooMany.add(table.getLast());
            }
        });
        System.out.println("Rows read with " + OLD_SHIFTS * 20 + " old sales:\n" + String.join("\n", table));
        assertEquals(List.of(), tooMany);
    }

    private static long total(Map<String, Long> tables) { return tables.values().stream().mapToLong(Long::longValue).sum(); }
}
