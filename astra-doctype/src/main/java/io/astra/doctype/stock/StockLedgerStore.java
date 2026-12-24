package io.astra.doctype.stock;

import io.astra.doctype.ledger.LedgerStore;
import io.astra.doctype.registry.DocTypeRegistry;
import io.astra.doctype.store.DocTables;
import io.astra.doctype.store.TenantTransactions;
import io.astra.doctype.tenant.TenantSettingsService;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.i18n.Message;
import io.astra.spi.stock.StockLedger;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The append-only stock ledger in {@code astra_stock_ledger}, with the balances it adds up to in
 * {@code astra_stock_balance}. Runs in the current tenant transaction (see {@link TenantTransactions}).
 *
 * <p>Every posting takes its locks in this order, so that two postings wait for each other and never deadlock: the
 * tenant's base currency (shared among postings), the voucher, the items (shared as well), then the balance rows by item
 * and warehouse. Everything that can be refused is checked before the first ledger row is written.
 */
@ApplicationScoped
public class StockLedgerStore implements StockLedger {

    private static final BigDecimal MAX_QTY = BigDecimal.TEN.pow(12);     // what the columns of astra_stock_ledger hold
    private static final BigDecimal MAX_RATE = BigDecimal.TEN.pow(12);
    private static final BigDecimal MAX_VALUE = BigDecimal.TEN.pow(14);

    /** The latest receipt of an item and warehouse that was not reversed. */
    private static final String LAST_RECEIPT = "FROM astra_stock_ledger r WHERE r.kind = 'Movement' AND r.qty > 0 AND NOT EXISTS ("
            + "SELECT 1 FROM astra_stock_voucher_row v WHERE v.voucher_type = r.voucher_type AND v.voucher_no = r.voucher_no "
            + "AND v.voucher_row = r.voucher_row AND v.kind = 'Reversal')";

    @Inject TenantTransactions tx;
    @Inject DocTypeRegistry registry;
    @Inject TenantSettingsService settings;
    @Inject BusinessClock clock;

    /** DocType of what is stocked. It has a Check {@code stocked} and a {@code stock_unit}; movements of unknown items are refused. */
    @ConfigProperty(name = "astra.stock.item-doctype", defaultValue = "Item")
    String itemDoctype;

    /** DocType of where stock is. One whose {@code active} is false takes no movements. */
    @ConfigProperty(name = "astra.stock.warehouse-doctype", defaultValue = "Warehouse")
    String warehouseDoctype;

    private record Place(String item, String warehouse) implements Comparable<Place> {
        private static final Comparator<Place> ORDER = Comparator.comparing(Place::item).thenComparing(Place::warehouse);

        @Override public int compareTo(Place other) { return ORDER.compare(this, other); }
    }

    private record Row(Posted posted, BigDecimal balanceQty, BigDecimal balanceValue) { }

    @Override
    public List<Posted> post(String voucherType, String voucherNo, LocalDate postingDate, List<Movement> movements) {
        Objects.requireNonNull(postingDate, "postingDate");
        if (movements.isEmpty()) return List.of();
        requireUsable(voucherNo, movements);
        return tx.inTenantTx(conn -> {
            ensurePartition(conn, postingDate);
            settings.lockBaseCurrency(conn);
            lockVoucher(conn, voucherType, voucherNo);
            if (!postedKinds(conn, voucherType, voucherNo).isEmpty()) throw DocValidationException.of("stock.voucher.already-posted", "voucher", voucherNo);
            lockItems(conn, true, new TreeSet<>(movements.stream().map(Movement::item).toList()));
            requireMasters(conn, movements);

            SortedMap<Place, StockValue> balances = lockBalances(conn, movements.stream().map(m -> new Place(m.item(), m.warehouse())).toList());
            List<Row> rows = new ArrayList<>();
            Map<String, BigDecimal> costs = new HashMap<>();
            for (Movement m : movements) {
                StockValue balance = balances.get(new Place(m.item(), m.warehouse()));
                BigDecimal qty = m.qty().setScale(StockValue.QTY_SCALE);
                if (!m.receipt()) {
                    BigDecimal cost = balance.costOf(qty.negate());
                    costs.put(m.row(), cost);
                    rows.add(move(balance, m, Kind.MOVEMENT, qty, StockValue.rateOf(cost, qty.negate()), cost.negate()));
                    continue;
                }
                BigDecimal cost = m.rate() != null ? StockValue.valueOf(qty, m.rate())
                        : m.value() != null ? m.value().setScale(StockValue.VALUE_SCALE) : costs.get(m.costOf());
                BigDecimal rate = m.rate() != null ? m.rate().setScale(StockValue.RATE_SCALE) : StockValue.rateOf(cost, qty);
                BigDecimal revaluation = balance.revaluationOnReceipt(qty, cost);
                balance.lastRate(rate);
                rows.add(move(balance, m, Kind.MOVEMENT, qty, rate, cost));
                if (revaluation.signum() != 0) rows.add(move(balance, m, Kind.REVALUATION, zeroQty(), null, revaluation));
            }
            claim(conn, voucherType, voucherNo, "Movement", movements.stream().map(Movement::row).toList());
            insert(conn, voucherType, voucherNo, postingDate, rows);
            save(conn, balances);
            return rows.stream().map(Row::posted).toList();
        });
    }

    @Override
    public List<Posted> reverse(String voucherType, String voucherNo) {
        return tx.inTenantTx(conn -> {
            LocalDate today = clock.today();
            ensurePartition(conn, today);
            settings.lockBaseCurrency(conn);
            lockVoucher(conn, voucherType, voucherNo);
            Set<String> kinds = postedKinds(conn, voucherType, voucherNo);
            if (kinds.contains("Reversal")) throw DocValidationException.of("stock.voucher.already-reversed", "voucher", voucherNo);
            if (kinds.isEmpty()) return List.of();

            // Last row first, so that a voucher taken back at once leads through the same balances as when it was posted.
            List<Posted> original = posted(conn, voucherType, voucherNo).reversed();
            lockItems(conn, true, new TreeSet<>(original.stream().map(Posted::item).toList()));
            SortedMap<Place, StockValue> balances = lockBalances(conn, original.stream().map(p -> new Place(p.item(), p.warehouse())).toList());
            List<Row> rows = new ArrayList<>();
            Map<Place, Posted> last = new TreeMap<>();
            Set<Place> receipts = new HashSet<>();
            for (Posted p : original) {
                Place place = new Place(p.item(), p.warehouse());
                rows.add(move(balances.get(place), p, Kind.REVERSAL, p.qty().negate(), p.rate(), p.value().negate()));
                last.put(place, p);
                if (p.kind() == Kind.MOVEMENT && p.qty().signum() > 0) receipts.add(place);
            }
            for (Place place : receipts) balances.get(place).lastRate(lastRateWithout(conn, place, voucherType, voucherNo));
            last.forEach((place, p) -> {
                StockValue balance = balances.get(place);
                BigDecimal misfit = balance.misfit();
                if (misfit.signum() != 0) rows.add(move(balance, p, Kind.REVALUATION, zeroQty(), null, misfit));
            });
            claim(conn, voucherType, voucherNo, "Reversal", original.stream().map(Posted::row).distinct().toList());
            insert(conn, voucherType, voucherNo, today, rows);
            save(conn, balances);
            return rows.stream().map(Row::posted).toList();
        });
    }

    @Override
    public Balance balance(String item, String warehouse) {
        return tx.inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT qty, value, last_rate FROM astra_stock_balance WHERE item = ? AND warehouse = ?")) {
                ps.setString(1, item);
                ps.setString(2, warehouse);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? new Balance(item, warehouse, rs.getBigDecimal(1), rs.getBigDecimal(2), rs.getBigDecimal(3))
                            : new Balance(item, warehouse, zeroQty(), BigDecimal.ZERO.setScale(StockValue.VALUE_SCALE), null);
                }
            }
        });
    }

    @Override
    public List<Balance> balances(String warehouse) {
        Objects.requireNonNull(warehouse, "warehouse");
        return balanceRows(warehouse, null).stream().map(r -> new Balance((String) r.get("item"), (String) r.get("warehouse"),
                (BigDecimal) r.get("qty"), (BigDecimal) r.get("value"), (BigDecimal) r.get("last_rate"))).toList();
    }

    /** Balances by warehouse and item; a null or blank argument matches all. */
    public List<Map<String, Object>> balanceRows(String warehouse, String item) {
        return tx.inTenantTx(conn -> LedgerStore.query(conn, "SELECT item, warehouse, qty, value, last_rate FROM astra_stock_balance "
                        + "WHERE (?::text IS NULL OR warehouse = ?) AND (?::text IS NULL OR item = ?) ORDER BY warehouse, item",
                Arrays.asList(nullable(warehouse), nullable(warehouse), nullable(item), nullable(item))));
    }

    /** Ledger rows, newest first; a null or blank argument matches all. */
    public List<Map<String, Object>> entries(String voucherNo, String item, String warehouse, int limit) {
        return tx.inTenantTx(conn -> LedgerStore.query(conn, "SELECT id, posting_date, item, warehouse, kind, qty, rate, value, balance_qty, balance_value, "
                        + "voucher_type, voucher_no, voucher_row, posted_by, posted_at FROM astra_stock_ledger "
                        + "WHERE (?::text IS NULL OR voucher_no = ?) AND (?::text IS NULL OR item = ?) AND (?::text IS NULL OR warehouse = ?) "
                        + "ORDER BY id DESC LIMIT ?",
                Arrays.asList(nullable(voucherNo), nullable(voucherNo), nullable(item), nullable(item), nullable(warehouse), nullable(warehouse), limit)));
    }

    @Override
    public boolean hasMoved(String item) {
        return existsUnderLock(item, "SELECT 1 FROM astra_stock_ledger WHERE item = ?");
    }

    @Override
    public boolean inStock(String item) {
        return existsUnderLock(item, "SELECT 1 FROM astra_stock_balance WHERE item = ? AND qty <> 0");
    }

    /** The question is asked in its own statement after the lock is held, so it sees what the last posting committed. */
    private boolean existsUnderLock(String item, String query) {
        return tx.inTenantTx(conn -> {
            lockItems(conn, false, new TreeSet<>(Set.of(item)));
            try (PreparedStatement ps = conn.prepareStatement("SELECT EXISTS (" + query + ")")) {
                ps.setString(1, item);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getBoolean(1);
                }
            }
        });
    }

    /**
     * Computes the tenant's balances from the ledger again. Waits for open postings and holds new ones off until this
     * transaction ends, so no movement is counted twice or missed; readers see the old balances until then.
     *
     * @return how many balances there are
     */
    public int rebuildBalances() {
        return tx.inTenantTx(conn -> {
            settings.lockForChange();
            try (PreparedStatement clear = conn.prepareStatement("DELETE FROM astra_stock_balance");
                 PreparedStatement fill = conn.prepareStatement("INSERT INTO astra_stock_balance (tenant_id, item, warehouse, qty, value, last_rate) "
                         + "SELECT l.tenant_id, l.item, l.warehouse, sum(l.qty), sum(l.value), "
                         + "(SELECT r.rate " + LAST_RECEIPT + " AND r.item = l.item AND r.warehouse = l.warehouse ORDER BY r.id DESC LIMIT 1) "
                         + "FROM astra_stock_ledger l GROUP BY l.tenant_id, l.item, l.warehouse")) {
                clear.executeUpdate();
                return fill.executeUpdate();
            }
        });
    }

    /**
     * Creates the monthly partition of a date; called at startup and before every posting. Which months exist is not
     * remembered: a partition disappears again when the transaction that created it rolls back.
     */
    public void ensurePartition(Connection conn, LocalDate date) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT astra_stock_ledger_ensure_partition(?)")) {
            ps.setDate(1, Date.valueOf(date));
            ps.execute();
        }
    }

    // --- Checks ---

    /** What the movements themselves show to be wrong, all at once. */
    private static void requireUsable(String voucherNo, List<Movement> movements) {
        List<Message> errors = new ArrayList<>();
        Set<String> rows = new HashSet<>();
        Map<String, Movement> issued = new HashMap<>();   // not yet brought into another warehouse
        for (Movement m : movements) {
            if (m.item() == null) errors.add(Message.of("stock.item.unknown", "item", ""));
            if (m.warehouse() == null) errors.add(Message.of("stock.warehouse.unknown", "warehouse", ""));
            if (!rows.add(m.row())) errors.add(Message.of("stock.voucher.row-repeated", "voucher", voucherNo, "row", m.row()));
            if (!fits(m.qty(), StockValue.QTY_SCALE, MAX_QTY) || m.qty().signum() != (m.receipt() ? 1 : -1)) {
                errors.add(Message.of("stock.qty.invalid", "item", m.item(), "value", (m.receipt() ? m.qty() : m.qty().negate()).toString(), "digits", StockValue.QTY_SCALE));
                continue;
            }
            if (m.rate() != null) requireCost(m, m.rate(), StockValue.RATE_SCALE, MAX_RATE, errors);
            if (m.value() != null) requireCost(m, m.value(), StockValue.VALUE_SCALE, MAX_VALUE, errors);
            if (!m.receipt()) issued.put(m.row(), m);
            if (m.costOf() != null) {
                Movement source = issued.remove(m.costOf());
                if (source == null || !Objects.equals(source.item(), m.item()) || source.qty().negate().compareTo(m.qty()) != 0) {
                    errors.add(Message.of("stock.transfer.source", "row", m.row(), "source", m.costOf()));
                }
            }
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    private static void requireCost(Movement m, BigDecimal cost, int digits, BigDecimal max, List<Message> errors) {
        if (cost.signum() < 0 || !fits(cost, digits, max)) {
            errors.add(Message.of("stock.cost.invalid", "item", m.item(), "value", cost.toString(), "digits", digits));
        }
    }

    /** Compared before it is ever expanded: a number like 1e60000000 is small until somebody writes it out. */
    private static boolean fits(BigDecimal v, int digits, BigDecimal max) {
        return v.abs().compareTo(max) < 0 && v.stripTrailingZeros().scale() <= digits;
    }

    /** Items and warehouses as they are now; the items cannot change their unit any more, their locks are held. */
    private void requireMasters(Connection conn, List<Movement> movements) throws SQLException {
        List<Message> errors = new ArrayList<>();
        if (registry.find(itemDoctype).isPresent()) {
            Map<String, String[]> items = masters(conn, itemDoctype, movements.stream().map(Movement::item).toList(), "stocked", "stock_unit");
            for (Movement m : movements) {
                String[] item = items.get(m.item());
                if (item == null) errors.add(Message.of("stock.item.unknown", "item", m.item()));
                else if (!"true".equals(item[0])) errors.add(Message.of("stock.item.not-stocked", "item", m.item()));
                else if (!Objects.equals(item[1], m.unit())) errors.add(Message.of("stock.item.unit", "item", m.item(), "expected", item[1], "unit", m.unit()));
            }
        }
        if (registry.find(warehouseDoctype).isPresent()) {
            Map<String, String[]> warehouses = masters(conn, warehouseDoctype, movements.stream().map(Movement::warehouse).toList(), "active");
            for (String name : movements.stream().map(Movement::warehouse).distinct().toList()) {
                String[] warehouse = warehouses.get(name);
                if (warehouse == null) errors.add(Message.of("stock.warehouse.unknown", "warehouse", name));
                else if ("false".equals(warehouse[0])) errors.add(Message.of("stock.warehouse.inactive", "warehouse", name));
            }
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors.stream().distinct().toList());
    }

    private Map<String, String[]> masters(Connection conn, String doctype, Collection<String> names, String... fields) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT name");
        for (String f : fields) sql.append(", data->>'").append(f).append('\'');
        sql.append(" FROM ").append(DocTables.of(registry.require(doctype))).append(" WHERE doctype = ? AND name = ANY(?)");
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, doctype);
            ps.setArray(2, conn.createArrayOf("text", names.stream().distinct().toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                Map<String, String[]> out = new HashMap<>();
                while (rs.next()) {
                    String[] values = new String[fields.length];
                    for (int i = 0; i < fields.length; i++) values[i] = rs.getString(i + 2);
                    out.put(rs.getString(1), values);
                }
                return out;
            }
        }
    }

    // --- Locks ---

    /** Held until the transaction ends: shared by postings, exclusive for whoever wants to know that there are none. */
    private static void lockItems(Connection conn, boolean shared, SortedSet<String> items) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT " + (shared ? "pg_advisory_xact_lock_shared" : "pg_advisory_xact_lock")
                + "(hashtextextended('astra_stock_item/' || ? || '/' || i, 0)) FROM unnest(?::text[]) AS i")) {
            ps.setString(1, TenantContext.require());
            ps.setArray(2, conn.createArrayOf("text", items.toArray()));
            ps.execute();
        }
    }

    /** Two requests with the same voucher: the second one waits here, and then finds what the first one posted. */
    private static void lockVoucher(Connection conn, String voucherType, String voucherNo) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended('astra_stock_voucher/' || ? || '/' || ? || '/' || ?, 0))")) {
            ps.setString(1, TenantContext.require());
            ps.setString(2, voucherType);
            ps.setString(3, voucherNo);
            ps.execute();
        }
    }

    /**
     * The balances of all places, locked in one order for everybody. Rows that do not exist yet are inserted first, in the
     * same order: without a row there would be nothing for a second first movement to wait for.
     */
    private static SortedMap<Place, StockValue> lockBalances(Connection conn, Collection<Place> places) throws SQLException {
        SortedMap<Place, StockValue> out = new TreeMap<>();
        for (Place p : places) out.put(p, null);
        try (PreparedStatement create = conn.prepareStatement("INSERT INTO astra_stock_balance (tenant_id, item, warehouse) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")) {
            for (Place p : out.keySet()) {
                create.setString(1, TenantContext.require());
                create.setString(2, p.item());
                create.setString(3, p.warehouse());
                create.addBatch();
            }
            create.executeBatch();
        }
        Place[] all = out.keySet().toArray(Place[]::new);
        try (PreparedStatement lock = conn.prepareStatement("SELECT b.item, b.warehouse, b.qty, b.value, b.last_rate FROM astra_stock_balance b "
                + "JOIN unnest(?::text[], ?::text[]) AS p (item, warehouse) ON p.item = b.item AND p.warehouse = b.warehouse "
                + "ORDER BY b.item, b.warehouse FOR UPDATE OF b")) {
            lock.setArray(1, conn.createArrayOf("text", Arrays.stream(all).map(Place::item).toArray()));
            lock.setArray(2, conn.createArrayOf("text", Arrays.stream(all).map(Place::warehouse).toArray()));
            try (ResultSet rs = lock.executeQuery()) {
                while (rs.next()) out.put(new Place(rs.getString(1), rs.getString(2)), new StockValue(rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getBigDecimal(5)));
            }
        }
        return out;
    }

    // --- Rows ---

    private static Row move(StockValue balance, Movement m, Kind kind, BigDecimal qty, BigDecimal rate, BigDecimal value) {
        return move(balance, new Posted(m.row(), m.item(), m.warehouse(), kind, qty, rate, value));
    }

    private static Row move(StockValue balance, Posted p, Kind kind, BigDecimal qty, BigDecimal rate, BigDecimal value) {
        return move(balance, new Posted(p.row(), p.item(), p.warehouse(), kind, qty, rate, value));
    }

    private static Row move(StockValue balance, Posted p) {
        balance.add(p.qty(), p.value());
        if (balance.qty().abs().compareTo(MAX_QTY) >= 0 || balance.value().abs().compareTo(MAX_VALUE) >= 0
                || p.value().abs().compareTo(MAX_VALUE) >= 0 || p.rate() != null && p.rate().compareTo(MAX_RATE) >= 0) {
            throw DocValidationException.of("stock.balance.out-of-range", "item", p.item(), "warehouse", p.warehouse());
        }
        return new Row(p, balance.qty(), balance.value());
    }

    private static Set<String> postedKinds(Connection conn, String voucherType, String voucherNo) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT DISTINCT kind FROM astra_stock_voucher_row WHERE voucher_type = ? AND voucher_no = ?")) {
            ps.setString(1, voucherType);
            ps.setString(2, voucherNo);
            try (ResultSet rs = ps.executeQuery()) {
                Set<String> out = new HashSet<>();
                while (rs.next()) out.add(rs.getString(1));
                return out;
            }
        }
    }

    /** What a voucher that was not reversed has posted, in order. */
    private static List<Posted> posted(Connection conn, String voucherType, String voucherNo) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT voucher_row, item, warehouse, kind, qty, rate, value FROM astra_stock_ledger "
                + "WHERE voucher_type = ? AND voucher_no = ? ORDER BY id")) {
            ps.setString(1, voucherType);
            ps.setString(2, voucherNo);
            try (ResultSet rs = ps.executeQuery()) {
                List<Posted> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(new Posted(rs.getString(1), rs.getString(2), rs.getString(3), Kind.valueOf(rs.getString(4).toUpperCase(Locale.ROOT)),
                            rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getBigDecimal(7)));
                }
                return out;
            }
        }
    }

    /** The last known rate once the voucher, whose reversal is not written yet, no longer counts. */
    private static BigDecimal lastRateWithout(Connection conn, Place place, String voucherType, String voucherNo) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT r.rate " + LAST_RECEIPT + " AND r.item = ? AND r.warehouse = ? "
                + "AND NOT (r.voucher_type = ? AND r.voucher_no = ?) ORDER BY r.id DESC LIMIT 1")) {
            ps.setString(1, place.item());
            ps.setString(2, place.warehouse());
            ps.setString(3, voucherType);
            ps.setString(4, voucherNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getBigDecimal(1) : null;
            }
        }
    }

    /** The unique key behind this refuses a second posting even if the checks above it were ever bypassed. */
    private static void claim(Connection conn, String voucherType, String voucherNo, String kind, List<String> rows) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO astra_stock_voucher_row (tenant_id, voucher_type, voucher_no, voucher_row, kind) "
                + "SELECT ?, ?, ?, r, ? FROM unnest(?::text[]) AS r")) {
            ps.setString(1, TenantContext.require());
            ps.setString(2, voucherType);
            ps.setString(3, voucherNo);
            ps.setString(4, kind);
            ps.setArray(5, conn.createArrayOf("text", rows.toArray()));
            ps.executeUpdate();
        }
    }

    private static void insert(Connection conn, String voucherType, String voucherNo, LocalDate date, List<Row> rows) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO astra_stock_ledger (tenant_id, posting_date, item, warehouse, kind, qty, rate, value, "
                + "balance_qty, balance_value, voucher_type, voucher_no, voucher_row, posted_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            for (Row r : rows) {
                Posted p = r.posted();
                ps.setString(1, TenantContext.require());
                ps.setDate(2, Date.valueOf(date));
                ps.setString(3, p.item());
                ps.setString(4, p.warehouse());
                ps.setString(5, p.kind().name().charAt(0) + p.kind().name().substring(1).toLowerCase(Locale.ROOT));
                ps.setBigDecimal(6, p.qty());
                ps.setBigDecimal(7, p.rate());
                ps.setBigDecimal(8, p.value());
                ps.setBigDecimal(9, r.balanceQty());
                ps.setBigDecimal(10, r.balanceValue());
                ps.setString(11, voucherType);
                ps.setString(12, voucherNo);
                ps.setString(13, p.row());
                ps.setString(14, LedgerStore.currentUser());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void save(Connection conn, SortedMap<Place, StockValue> balances) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE astra_stock_balance SET qty = ?, value = ?, last_rate = ? WHERE item = ? AND warehouse = ?")) {
            for (Map.Entry<Place, StockValue> e : balances.entrySet()) {
                ps.setBigDecimal(1, e.getValue().qty());
                ps.setBigDecimal(2, e.getValue().value());
                ps.setBigDecimal(3, e.getValue().lastRate());
                ps.setString(4, e.getKey().item());
                ps.setString(5, e.getKey().warehouse());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static BigDecimal zeroQty() { return BigDecimal.ZERO.setScale(StockValue.QTY_SCALE); }

    private static Object nullable(String v) { return v == null || v.isBlank() ? null : v; }
}
