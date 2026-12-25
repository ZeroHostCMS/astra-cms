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
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.Currency;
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
 * <p><b>Locks.</b> Everybody takes them in this order and keeps them until the transaction ends:
 * <ol>
 *   <li>the tenant's base currency: shared by postings, reversals and questions about an item; exclusive for a change of
 *       the currency and for {@link #rebuildBalances};</li>
 *   <li>the voucher;</li>
 *   <li>the items, in order: shared by postings and reversals, exclusive for {@link #hasMoved} and {@link #inStock};</li>
 *   <li>the balance rows, by item and warehouse;</li>
 *   <li>the creation of a partition, only when the month has none. It comes last: whoever holds it needs nothing more
 *       from the stock ledger, and that is why the many who may wait for it always get it.</li>
 * </ol>
 * One posting, reversal, question or rebuild per transaction therefore never deadlocks with another. A transaction that
 * makes several starts over at the top while it holds the end of the list, and two of those can deadlock; PostgreSQL then
 * ends one of them.
 *
 * <p>Everything that can be refused is checked before the first ledger row is written.
 */
@ApplicationScoped
public class StockLedgerStore implements StockLedger {

    private static final BigDecimal MAX_QTY = BigDecimal.TEN.pow(12);     // what the columns of astra_stock_ledger hold
    private static final BigDecimal MAX_RATE = BigDecimal.TEN.pow(12);
    private static final BigDecimal MAX_VALUE = BigDecimal.TEN.pow(14);
    private static final int YEARS_BACK = 10;    // each month in use has its own partition, so a mistyped year must not make one
    private static final int YEARS_AHEAD = 1;

    private static final String RECEIPTS = "FROM astra_stock_ledger r WHERE r.kind = 'Movement' AND r.qty > 0 AND NOT EXISTS ("
            + "SELECT 1 FROM astra_stock_voucher_row v WHERE v.voucher_type = r.voucher_type AND v.voucher_no = r.voucher_no "
            + "AND v.voucher_row = r.voucher_row AND v.kind = 'Reversal')";

    /**
     * The last known rate of a place, by the rules of {@link StockLedger}: of the latest purchase, or else of the first
     * other receipt that had one. Reversed receipts do not count.
     *
     * @param place the condition on {@code r} that picks the place; it appears twice
     */
    private static String lastRate(String place) {
        return "coalesce((SELECT r.rate " + RECEIPTS + " AND r.purchase AND " + place + " ORDER BY r.id DESC LIMIT 1), "
                + "(SELECT r.rate " + RECEIPTS + " AND NOT r.purchase AND r.rate > 0 AND " + place + " ORDER BY r.id LIMIT 1))";
    }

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

    private record Row(Posted posted, boolean purchase, BigDecimal balanceQty, BigDecimal balanceValue) { }

    @Override
    public List<Posted> post(String voucherType, String voucherNo, LocalDate postingDate, List<Movement> movements) {
        Objects.requireNonNull(postingDate, "postingDate");
        if (movements.isEmpty()) return List.of();
        requireUsable(voucherNo, movements);
        return tx.inTenantTx(conn -> {
            requireDate(postingDate);
            Currency currency = settings.lockBaseCurrency(conn);
            lockVoucher(conn, voucherType, voucherNo);
            if (!postedKinds(conn, voucherType, voucherNo).isEmpty()) throw DocValidationException.of("stock.voucher.already-posted", "voucher", voucherNo);
            lockItems(conn, true, new TreeSet<>(movements.stream().map(Movement::item).toList()));
            requireMasters(conn, movements);

            SortedMap<Place, StockValue> balances = lockBalances(conn, currency, movements.stream().map(m -> new Place(m.item(), m.warehouse())).toList());
            List<Row> rows;
            try {
                rows = valued(movements, balances);
            } catch (DocValidationException refused) {
                forgetUnmoved(conn, balances.keySet());   // the caller may go on without this voucher and commit
                throw refused;
            }
            ensurePartition(conn, postingDate);
            claim(conn, voucherType, voucherNo, movements.stream().map(Movement::row).toList());
            insert(conn, voucherType, voucherNo, postingDate, rows);
            save(conn, balances);
            for (Row r : rows) balances.remove(new Place(r.posted().item(), r.posted().warehouse()));
            forgetUnmoved(conn, balances.keySet());
            return rows.stream().map(Row::posted).toList();
        });
    }

    /** What each movement costs, in order; {@code balances} are then what they leave. Refuses what the columns cannot hold. */
    private static List<Row> valued(List<Movement> movements, Map<Place, StockValue> balances) {
        List<Row> rows = new ArrayList<>();
        Map<String, BigDecimal> costs = new HashMap<>();
        for (Movement m : movements) {
            StockValue balance = balances.get(new Place(m.item(), m.warehouse()));
            BigDecimal qty = m.qty().setScale(StockValue.QTY_SCALE);
            if (m.reason() == Reason.COUNT) {
                BigDecimal counted = qty;
                qty = counted.subtract(balance.qty());
                if (qty.signum() == 0) continue;
                if (qty.signum() > 0) {
                    BigDecimal found = balance.worthOf(counted).subtract(balance.value());
                    BigDecimal rate = StockValue.rateOf(found, qty);
                    if (balance.lastRate() == null && rate.signum() > 0) balance.lastRate(rate);
                    rows.add(move(balance, m, Kind.MOVEMENT, qty, rate, found));
                    continue;
                }
            }
            if (qty.signum() < 0) {
                BigDecimal cost = balance.costOf(qty.negate());
                costs.put(m.row(), cost);
                rows.add(move(balance, m, Kind.MOVEMENT, qty, StockValue.rateOf(cost, qty.negate()), cost.negate()));
                continue;
            }
            BigDecimal cost = m.rate() != null ? balance.valueOf(qty, m.rate())
                    : m.value() != null ? balance.payable(m.value()) : costs.get(m.costOf());
            BigDecimal rate = m.rate() != null ? m.rate().setScale(StockValue.RATE_SCALE) : StockValue.rateOf(cost, qty);
            BigDecimal revaluation = balance.revaluationOnReceipt(qty, cost);
            // Free goods say nothing about what the item costs: a rate of zero would make shortages free and switch the check
            // of reversals off.
            boolean purchase = m.reason() == Reason.PURCHASE && rate.signum() > 0;
            // What comes back or from another warehouse has a price of its own past; it only helps when nothing else is known.
            if (purchase || balance.lastRate() == null && rate.signum() > 0) balance.lastRate(rate);
            rows.add(move(balance, new Posted(m.row(), m.item(), m.warehouse(), Kind.MOVEMENT, qty, rate, cost), purchase));
            if (revaluation.signum() != 0) rows.add(move(balance, m, Kind.REVALUATION, zeroQty(), null, revaluation));
        }
        return rows;
    }

    @Override
    public List<Posted> reverse(String voucherType, String voucherNo) {
        return tx.inTenantTx(conn -> {
            LocalDate today = clock.today();
            Currency currency = settings.lockBaseCurrency(conn);
            lockVoucher(conn, voucherType, voucherNo);
            Set<String> kinds = postedKinds(conn, voucherType, voucherNo);
            if (kinds.contains("Reversal")) throw DocValidationException.of("stock.voucher.already-reversed", "voucher", voucherNo);
            if (kinds.isEmpty()) return List.of();

            // Last row first, so that a voucher taken back at once leads through the same balances as when it was posted.
            List<Posted> original = posted(conn, voucherType, voucherNo).reversed();
            lockItems(conn, true, new TreeSet<>(original.stream().map(Posted::item).toList()));
            SortedMap<Place, StockValue> balances = lockBalances(conn, currency, original.stream().map(p -> new Place(p.item(), p.warehouse())).toList());
            Map<Place, BigDecimal[]> before = new HashMap<>();
            balances.forEach((place, b) -> before.put(place, new BigDecimal[] {b.qty(), b.value()}));
            List<Row> rows = new ArrayList<>();
            Map<Place, Posted> last = new TreeMap<>();
            Set<Place> receipts = new HashSet<>();
            for (Posted p : original) {
                Place place = new Place(p.item(), p.warehouse());
                rows.add(move(balances.get(place), p, Kind.REVERSAL, p.qty().negate(), p.rate(), p.value().negate()));
                last.put(place, p);
                if (p.kind() == Kind.MOVEMENT && p.qty().signum() > 0) receipts.add(place);
            }
            lastRatesWithout(conn, receipts, voucherType, voucherNo).forEach((place, rate) -> balances.get(place).lastRate(rate));
            last.forEach((place, p) -> {
                StockValue balance = balances.get(place);
                BigDecimal misfit = balance.misfit(before.get(place)[0], before.get(place)[1]);
                if (misfit.signum() != 0) rows.add(move(balance, p, Kind.REVALUATION, zeroQty(), null, misfit));
            });
            ensurePartition(conn, today);
            claimReversal(conn, voucherType, voucherNo);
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
        return balanceRows(warehouse, null, null, null, null).stream().map(r -> new Balance((String) r.get("item"), (String) r.get("warehouse"),
                (BigDecimal) r.get("qty"), (BigDecimal) r.get("value"), (BigDecimal) r.get("last_rate"))).toList();
    }

    @Override
    public List<String> warehousesInStock() {
        return tx.inTenantTx(conn -> LedgerStore.query(conn, "SELECT DISTINCT warehouse FROM astra_stock_balance WHERE qty <> 0 ORDER BY warehouse", List.of()))
                .stream().map(r -> (String) r.get("warehouse")).toList();
    }

    /** One page of balances and the cursor of the page after it ({@code null} when this page is the last). */
    public record BalancePage(List<Map<String, Object>> rows, String next) { }

    /**
     * Balances by warehouse and item, continuing after {@code after} (a cursor from a previous page) when given; a null or
     * blank filter matches all.
     */
    public BalancePage balancePage(String warehouse, String item, String after, int limit) {
        String[] place = after == null || after.isBlank() ? new String[2] : place(after);
        List<Map<String, Object>> rows = balanceRows(warehouse, item, place[0], place[1], limit + 1);   // one more tells whether another page exists
        if (rows.size() <= limit) return new BalancePage(rows, null);
        Map<String, Object> last = rows.get(limit - 1);
        return new BalancePage(rows.subList(0, limit), Base64.getUrlEncoder().withoutPadding()
                .encodeToString((last.get("warehouse") + "\0" + last.get("item")).getBytes(StandardCharsets.UTF_8)));
    }

    /** The warehouse and item a cursor stands for. No name contains the separator: PostgreSQL cannot store it. */
    private static String[] place(String cursor) {
        try {
            String[] place = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\0", -1);
            if (place.length == 2) return place;
        } catch (IllegalArgumentException e) {
            // not base64: refused below like any other text that is no cursor
        }
        throw DocValidationException.of("doc.cursor.invalid");
    }

    /** @param limit null for all of them */
    private List<Map<String, Object>> balanceRows(String warehouse, String item, String afterWarehouse, String afterItem, Integer limit) {
        return tx.inTenantTx(conn -> LedgerStore.query(conn, "SELECT item, warehouse, qty, value, last_rate FROM astra_stock_balance "
                        + "WHERE (?::text IS NULL OR warehouse = ?) AND (?::text IS NULL OR item = ?) "
                        + "AND (?::text IS NULL OR (warehouse, item) > (?, ?)) ORDER BY warehouse, item LIMIT ?::int",
                Arrays.asList(nullable(warehouse), nullable(warehouse), nullable(item), nullable(item), afterWarehouse, afterWarehouse, afterItem, limit)));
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
    public Map<String, Instant> postedAt(String voucherType, Collection<String> voucherNos) {
        if (voucherNos.isEmpty()) return Map.of();
        return tx.inTenantTx(conn -> {
            Map<String, Instant> out = new HashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT voucher_no, min(posted_at) FROM astra_stock_ledger WHERE voucher_type = ? AND voucher_no = ANY (?) AND kind <> 'Reversal' GROUP BY voucher_no")) {
                ps.setString(1, voucherType);
                ps.setArray(2, conn.createArrayOf("text", voucherNos.toArray()));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.put(rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant());
                }
            }
            return out;
        });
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
            settings.lockBaseCurrency(conn);   // a transaction that posts after this question would otherwise ask for it out of order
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
                         + lastRate("r.item = l.item AND r.warehouse = l.warehouse") + " "
                         + "FROM astra_stock_ledger l GROUP BY l.tenant_id, l.item, l.warehouse")) {
                clear.executeUpdate();
                return fill.executeUpdate();
            }
        });
    }

    /**
     * Creates the monthly partition of a date; called at startup and before every posting writes. Which months exist is not
     * remembered: a partition disappears again when the transaction that created it rolls back.
     */
    public void ensurePartition(Connection conn, LocalDate date) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT astra_stock_ledger_ensure_partition(?)")) {
            ps.setDate(1, Date.valueOf(date));
            ps.execute();
        }
    }

    // --- Checks ---

    private void requireDate(LocalDate date) {
        LocalDate today = clock.today();
        LocalDate from = today.minusYears(YEARS_BACK);
        LocalDate to = today.plusYears(YEARS_AHEAD);
        if (date.isBefore(from) || date.isAfter(to)) throw DocValidationException.of("stock.date.out-of-range", "date", date, "from", from, "to", to);
    }

    /** What the movements themselves show to be wrong, all at once. */
    private static void requireUsable(String voucherNo, List<Movement> movements) {
        List<Message> errors = new ArrayList<>();
        Set<String> rows = new HashSet<>();
        Map<String, Movement> issued = new HashMap<>();   // not yet brought into another warehouse
        for (Movement m : movements) {
            if (m.item() == null) errors.add(Message.of("stock.item.unknown", "item", ""));
            if (m.warehouse() == null) errors.add(Message.of("stock.warehouse.unknown", "warehouse", ""));
            if (!rows.add(m.row())) errors.add(Message.of("stock.voucher.row-repeated", "voucher", voucherNo, "row", m.row()));
            if (m.reason() == Reason.COUNT) {
                if (m.qty().signum() < 0 || !fits(m.qty(), StockValue.QTY_SCALE, MAX_QTY)) {
                    errors.add(Message.of("stock.qty.count-invalid", "item", m.item(), "value", m.qty().toString(), "digits", StockValue.QTY_SCALE));
                }
                continue;
            }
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
    private static SortedMap<Place, StockValue> lockBalances(Connection conn, Currency currency, Collection<Place> places) throws SQLException {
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
        try (PreparedStatement lock = conn.prepareStatement("SELECT b.item, b.warehouse, b.qty, b.value, b.last_rate FROM astra_stock_balance b "
                + "JOIN unnest(?::text[], ?::text[]) AS p (item, warehouse) ON p.item = b.item AND p.warehouse = b.warehouse "
                + "ORDER BY b.item, b.warehouse FOR UPDATE OF b")) {
            setPlaces(conn, lock, 1, out.keySet());
            try (ResultSet rs = lock.executeQuery()) {
                while (rs.next()) out.put(new Place(rs.getString(1), rs.getString(2)), new StockValue(currency.getDefaultFractionDigits(), rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getBigDecimal(5)));
            }
        }
        return out;
    }

    // --- Rows ---

    private static Row move(StockValue balance, Movement m, Kind kind, BigDecimal qty, BigDecimal rate, BigDecimal value) {
        return move(balance, new Posted(m.row(), m.item(), m.warehouse(), kind, qty, rate, value), false);
    }

    private static Row move(StockValue balance, Posted p, Kind kind, BigDecimal qty, BigDecimal rate, BigDecimal value) {
        return move(balance, new Posted(p.row(), p.item(), p.warehouse(), kind, qty, rate, value), false);
    }

    private static Row move(StockValue balance, Posted p, boolean purchase) {
        balance.add(p.qty(), p.value());
        if (balance.qty().abs().compareTo(MAX_QTY) >= 0 || balance.value().abs().compareTo(MAX_VALUE) >= 0 || p.value().abs().compareTo(MAX_VALUE) >= 0) {
            throw DocValidationException.of("stock.balance.out-of-range", "item", p.item(), "warehouse", p.warehouse());
        }
        return new Row(p, purchase, balance.qty(), balance.value());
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

    /** The last known rate of each place once the voucher, whose reversal is not written yet, no longer counts; null when there is none. */
    private static Map<Place, BigDecimal> lastRatesWithout(Connection conn, Collection<Place> places, String voucherType, String voucherNo) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT p.item, p.warehouse, "
                + lastRate("r.item = p.item AND r.warehouse = p.warehouse AND NOT (r.voucher_type = ? AND r.voucher_no = ?)")
                + " FROM unnest(?::text[], ?::text[]) AS p (item, warehouse)")) {
            for (int i = 0; i < 4; i += 2) {
                ps.setString(i + 1, voucherType);
                ps.setString(i + 2, voucherNo);
            }
            setPlaces(conn, ps, 5, places);
            try (ResultSet rs = ps.executeQuery()) {
                Map<Place, BigDecimal> out = new HashMap<>();
                while (rs.next()) out.put(new Place(rs.getString(1), rs.getString(2)), rs.getBigDecimal(3));
                return out;
            }
        }
    }

    /** Sets two parameters for {@code unnest}: the items and the warehouses. */
    private static void setPlaces(Connection conn, PreparedStatement ps, int first, Collection<Place> places) throws SQLException {
        ps.setArray(first, conn.createArrayOf("text", places.stream().map(Place::item).toArray()));
        ps.setArray(first + 1, conn.createArrayOf("text", places.stream().map(Place::warehouse).toArray()));
    }

    /** The unique key behind this refuses a second posting even if the checks above it were ever bypassed. */
    private static void claim(Connection conn, String voucherType, String voucherNo, List<String> rows) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO astra_stock_voucher_row (tenant_id, voucher_type, voucher_no, voucher_row, kind) "
                + "SELECT ?, ?, ?, r, 'Movement' FROM unnest(?::text[]) AS r")) {
            ps.setString(1, TenantContext.require());
            ps.setString(2, voucherType);
            ps.setString(3, voucherNo);
            ps.setArray(4, conn.createArrayOf("text", rows.toArray()));
            ps.executeUpdate();
        }
    }

    /** Every row the voucher claimed, those of counts that moved nothing included, so that it is reversed once. */
    private static void claimReversal(Connection conn, String voucherType, String voucherNo) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO astra_stock_voucher_row (tenant_id, voucher_type, voucher_no, voucher_row, kind) "
                + "SELECT tenant_id, voucher_type, voucher_no, voucher_row, 'Reversal' FROM astra_stock_voucher_row "
                + "WHERE voucher_type = ? AND voucher_no = ? AND kind = 'Movement'")) {
            ps.setString(1, voucherType);
            ps.setString(2, voucherNo);
            ps.executeUpdate();
        }
    }

    private static void insert(Connection conn, String voucherType, String voucherNo, LocalDate date, List<Row> rows) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO astra_stock_ledger (tenant_id, posting_date, item, warehouse, kind, qty, rate, value, "
                + "balance_qty, balance_value, voucher_type, voucher_no, voucher_row, posted_by, purchase) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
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
                ps.setBoolean(15, r.purchase());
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

    /**
     * Removes the balance rows of places without a ledger row, which were only made to lock them for a count that then
     * found nothing or a voucher that was refused. Whoever waits to create the same row does so after this transaction.
     */
    private static void forgetUnmoved(Connection conn, Collection<Place> places) throws SQLException {
        if (places.isEmpty()) return;
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM astra_stock_balance b USING unnest(?::text[], ?::text[]) AS p (item, warehouse) "
                + "WHERE b.item = p.item AND b.warehouse = p.warehouse AND NOT EXISTS (SELECT 1 FROM astra_stock_ledger l WHERE l.item = b.item AND l.warehouse = b.warehouse)")) {
            setPlaces(conn, ps, 1, places);
            ps.executeUpdate();
        }
    }

    private static BigDecimal zeroQty() { return BigDecimal.ZERO.setScale(StockValue.QTY_SCALE); }

    private static Object nullable(String v) { return v == null || v.isBlank() ? null : v; }
}
