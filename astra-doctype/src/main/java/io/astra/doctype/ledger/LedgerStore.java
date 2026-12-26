package io.astra.doctype.ledger;

import io.astra.doctype.registry.DocTypeRegistry;
import io.astra.doctype.store.TenantTransactions;
import io.astra.doctype.tenant.TenantSettingsService;
import io.astra.kernel.tenant.TenantRequest;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.money.ExchangeRates;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import io.quarkus.arc.Arc;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * The append-only general ledger in {@code astra_ledger}. Postings run in the current tenant
 * transaction (see {@link TenantTransactions}), so a voucher commits or rolls back with its document.
 *
 * <p><b>Locks.</b> A posting or reversal shares the tenant's base currency and then, only when its month has no partition
 * yet, takes the creation of one; both are kept until the transaction ends. The stock ledger has such a lock of its own.
 * A transaction that uses both ledgers posts to the stock ledger first and to this one after it: two that create months
 * in opposite orders deadlock, and PostgreSQL then ends one of them.
 */
@ApplicationScoped
public class LedgerStore implements GeneralLedger {

    @Inject TenantTransactions tx;
    @Inject DocTypeRegistry registry;
    @Inject Messages messages;
    @Inject TenantProfile tenant;
    @Inject BusinessClock clock;
    @Inject TenantSettingsService settings;
    @Inject ExchangeRates rates;

    /** DocType whose documents form the chart of accounts; postings to unknown accounts are refused. */
    @ConfigProperty(name = "astra.ledger.account-doctype", defaultValue = "Account")
    String accountDoctype;

    private static final int YEARS_BACK = 10;    // as in the stock ledger: each month in use has its own partition, so a mistyped year must not make one
    private static final int YEARS_AHEAD = 1;

    @Override
    public void post(String voucherType, String voucherNo, LocalDate postingDate, List<Entry> entries, String remarks) {
        Set<Currency> currencies = new HashSet<>();
        for (Entry e : entries) currencies.add(e.currency());
        if (currencies.size() > 1) throw DocValidationException.of("ledger.voucher.mixed-currencies", "voucher", voucherNo);
        post(voucherType, voucherNo, postingDate, currencies.isEmpty() ? null : currencies.iterator().next(), null, entries, remarks);
    }

    @Override
    public void post(String voucherType, String voucherNo, LocalDate postingDate, Currency currency, BigDecimal exchangeRate,
                     List<Entry> entries, String remarks) {
        for (Entry e : entries) {
            if (e.debit().signum() < 0 || e.credit().signum() < 0) throw DocValidationException.of("ledger.amount.negative", "account", e.account());
            if (e.currency() != null && !e.currency().equals(currency)) throw DocValidationException.of("ledger.voucher.mixed-currencies", "voucher", voucherNo);
        }
        if (exchangeRate != null && exchangeRate.signum() <= 0) {
            throw DocValidationException.of("money.rate.invalid", "field", "exchange_rate", "value", exchangeRate.toPlainString(), "digits", ExchangeRateService.SCALE);
        }
        List<Entry> given = entries.stream().filter(e -> e.debit().signum() != 0 || e.credit().signum() != 0).toList();
        if (given.isEmpty()) return;
        BigDecimal debit = total(given, Entry::debit);
        BigDecimal credit = total(given, Entry::credit);
        if (debit.compareTo(credit) != 0) {
            throw DocValidationException.of("ledger.voucher.unbalanced", "voucher", voucherNo, "debit", debit, "credit", credit);
        }
        tx.inTenantTx(conn -> {
            requireDate(postingDate);
            Currency base = settings.lockBaseCurrency(conn);
            Currency own = currency == null ? base : currency;
            List<Entry> rounded = balanced(given.stream().map(e -> each(e, own, v -> Money.rounded(v, own).amount())).toList(), given, own);
            List<Entry> txn = rounded.stream().filter(e -> e.debit().signum() != 0 || e.credit().signum() != 0).toList();
            if (txn.isEmpty()) return null;
            requireAccounts(conn, txn);
            ensurePartition(conn, postingDate);
            if (own.equals(base)) {
                insert(conn, voucherType, voucherNo, postingDate, txn.stream().map(e -> new Line(e, null, null)).toList(), false, remarks);
                return null;
            }
            BigDecimal rate = exchangeRate != null ? exchangeRate : rates.rate(own, base, postingDate);
            UnaryOperator<BigDecimal> toBase = exchangeRate != null
                    ? v -> Money.rounded(v.multiply(exchangeRate), base).amount()
                    : v -> rates.convert(new Money(v, own), base, postingDate).amount();
            List<Entry> converted = balanced(txn.stream().map(e -> each(e, base, toBase)).toList(), txn, base);
            List<Line> lines = new ArrayList<>();
            for (int i = 0; i < converted.size(); i++) lines.add(new Line(converted.get(i), txn.get(i), rate));
            insert(conn, voucherType, voucherNo, postingDate, lines, false, remarks);
            return null;
        });
    }

    /** An entry as stored: its amounts in the base currency and, when it was made in another one, its own and the rate. */
    private record Line(Entry base, Entry txn, BigDecimal rate) {
        Line mirrored() { return new Line(swap(base), txn == null ? null : swap(txn), rate); }

        private static Entry swap(Entry e) { return new Entry(e.account(), e.party(), e.credit(), e.debit(), e.currency()); }
    }

    private static Entry each(Entry e, Currency currency, UnaryOperator<BigDecimal> amount) {
        return new Entry(e.account(), e.party(), amount.apply(e.debit()), amount.apply(e.credit()), currency);
    }

    private static BigDecimal total(List<Entry> entries, Function<Entry, BigDecimal> side) {
        return entries.stream().map(side).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * Entries that balanced before each was rounded may be a few units apart after it. The difference is added to the
     * largest entry of the smaller side, where it is least; adding keeps every amount positive.
     *
     * @param given the same entries before rounding, which say what side each is on even when it rounds to nothing
     */
    static List<Entry> balanced(List<Entry> entries, List<Entry> given, Currency currency) {
        BigDecimal difference = total(entries, Entry::debit).subtract(total(entries, Entry::credit));
        if (difference.signum() == 0) return entries;
        boolean onCredit = difference.signum() > 0;
        Function<Entry, BigDecimal> side = onCredit ? Entry::credit : Entry::debit;
        Function<Entry, BigDecimal> other = onCredit ? Entry::debit : Entry::credit;
        int largest = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (other.apply(given.get(i)).signum() != 0) continue;
            if (largest < 0 || side.apply(entries.get(i)).compareTo(side.apply(entries.get(largest))) > 0) largest = i;
        }
        List<Entry> out = new ArrayList<>(entries);
        Entry e = entries.get(largest);
        out.set(largest, new Entry(e.account(), e.party(), onCredit ? e.debit() : e.debit().add(difference.abs()),
                onCredit ? e.credit().add(difference.abs()) : e.credit(), currency));
        return out;
    }

    @Override
    public void reverse(String voucherType, String voucherNo) {
        tx.inTenantTx(conn -> {
            List<Line> original = new ArrayList<>();
            boolean reversed = false;
            try (PreparedStatement ps = conn.prepareStatement("SELECT account, party, debit, credit, is_reversal, currency, txn_debit, "
                    + "txn_credit, exchange_rate FROM astra_ledger WHERE voucher_type = ? AND voucher_no = ? ORDER BY id")) {
                ps.setString(1, voucherType);
                ps.setString(2, voucherNo);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (rs.getBoolean(5)) {
                            reversed = true;
                            continue;
                        }
                        Entry base = new Entry(rs.getString(1), rs.getString(2), rs.getBigDecimal(3), rs.getBigDecimal(4));
                        Entry txn = rs.getString(6) == null ? null : new Entry(rs.getString(1), rs.getString(2),
                                rs.getBigDecimal(7), rs.getBigDecimal(8), Currency.getInstance(rs.getString(6)));
                        original.add(new Line(base, txn, rs.getBigDecimal(9)));
                    }
                }
            }
            if (reversed) throw DocValidationException.of("ledger.voucher.already-reversed", "voucher", voucherNo);
            if (original.isEmpty()) return null;
            LocalDate today = clock.today();
            ensurePartition(conn, today);
            insert(conn, voucherType, voucherNo, today, original.stream().map(Line::mirrored).toList(), true,
                    messages.text(Message.of("ledger.remarks.reversal", "voucher", voucherNo), tenant.defaultLocale()));
            return null;
        });
    }

    @Override
    public BigDecimal balance(String account, String party) {
        return balance("debit - credit", "true", account, party, tenant.baseCurrency());
    }

    @Override
    public BigDecimal balance(String account, String party, Currency currency) {
        if (currency.equals(tenant.baseCurrency())) return balance("debit - credit", "currency IS NULL", account, party, currency);
        return balance("txn_debit - txn_credit", "currency = '" + currency.getCurrencyCode() + "'", account, party, currency);
    }

    private BigDecimal balance(String amount, String only, String account, String party, Currency currency) {
        return tx.inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT coalesce(sum(" + amount + "), 0) FROM astra_ledger "
                    + "WHERE " + only + " AND account = ? AND (?::text IS NULL OR party = ?)")) {
                ps.setString(1, account);
                ps.setString(2, party);
                ps.setString(3, party);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return shown(rs.getBigDecimal(1), currency);
                }
            }
        });
    }

    /** At least two decimals, as the ledger always answered, and more only for currencies that have them. */
    private static BigDecimal shown(BigDecimal amount, Currency currency) {
        return amount.setScale(Math.max(2, currency.getDefaultFractionDigits()), RoundingMode.HALF_UP);
    }

    /** Per account, in the base currency: total debit, total credit and balance, for the current tenant. */
    public List<Map<String, Object>> trialBalance() {
        List<Map<String, Object>> rows = tx.inTenantTx(conn -> query(conn,
                "SELECT account, sum(debit) AS debit, sum(credit) AS credit, sum(debit - credit) AS balance "
                        + "FROM astra_ledger GROUP BY account ORDER BY account", List.of()));
        rows.forEach(r -> inCurrency(r, tenant.baseCurrency(), "debit", "credit", "balance"));
        return rows;
    }

    /** Entries, newest first. {@code debit} and {@code credit} are in the base currency, {@code txn_*} in the entry's own. */
    public List<Map<String, Object>> entries(String voucherNo, String account, int limit) {
        List<Map<String, Object>> rows = tx.inTenantTx(conn -> query(conn,
                "SELECT id, posting_date, account, party, debit, credit, voucher_type, voucher_no, is_reversal, remarks, "
                        + "posted_by, posted_at, tableoid::regclass::text AS partition, currency, coalesce(txn_debit, debit) AS txn_debit, "
                        + "coalesce(txn_credit, credit) AS txn_credit, coalesce(exchange_rate, 1) AS exchange_rate FROM astra_ledger "
                        + "WHERE (?::text IS NULL OR voucher_no = ?) AND (?::text IS NULL OR account = ?) "
                        + "ORDER BY id DESC LIMIT ?", Arrays.asList(nullable(voucherNo), nullable(voucherNo), nullable(account), nullable(account), limit)));
        for (Map<String, Object> r : rows) {
            Currency base = tenant.baseCurrency();
            Currency own = r.get("currency") == null ? base : Currency.getInstance(r.get("currency").toString());
            r.put("currency", own.getCurrencyCode());
            inCurrency(r, base, "debit", "credit");
            inCurrency(r, own, "txn_debit", "txn_credit");
            BigDecimal rate = ((BigDecimal) r.get("exchange_rate")).stripTrailingZeros();
            r.put("exchange_rate", rate.scale() < 0 ? rate.setScale(0) : rate);
        }
        return rows;
    }

    private static void inCurrency(Map<String, Object> row, Currency currency, String... columns) {
        for (String c : columns) row.put(c, shown((BigDecimal) row.get(c), currency));
    }

    /** The partitions of the ledger and how many of this tenant's rows each holds. */
    public List<Map<String, Object>> partitions() {
        return tx.inTenantTx(conn -> query(conn,
                "SELECT c.relname AS partition, pg_get_expr(c.relpartbound, c.oid) AS bounds, "
                        + "(SELECT count(*) FROM astra_ledger l WHERE l.tableoid = c.oid) AS rows "
                        + "FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                        + "WHERE i.inhparent = 'astra_ledger'::regclass ORDER BY c.relname", List.of()));
    }

    /**
     * Creates the monthly partition of a date; called at startup and before every posting writes. Which months exist is not
     * remembered: a partition disappears again when the transaction that created it rolls back.
     */
    public void ensurePartition(Connection conn, LocalDate date) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT astra_ledger_ensure_partition(?)")) {
            ps.setDate(1, Date.valueOf(date));
            ps.execute();
        }
    }

    private void requireDate(LocalDate date) {
        LocalDate today = clock.today();
        LocalDate from = today.minusYears(YEARS_BACK);
        LocalDate to = today.plusYears(YEARS_AHEAD);
        if (date.isBefore(from) || date.isAfter(to)) throw DocValidationException.of("ledger.date.out-of-range", "date", date, "from", from, "to", to);
    }

    private void insert(Connection conn, String voucherType, String voucherNo, LocalDate date, List<Line> lines,
                        boolean reversal, String remarks) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO astra_ledger (tenant_id, posting_date, account, party, debit, credit, voucher_type, voucher_no, "
                        + "is_reversal, remarks, posted_by, currency, txn_debit, txn_credit, exchange_rate) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            for (Line l : lines) {
                ps.setString(1, TenantContext.require());
                ps.setDate(2, Date.valueOf(date));
                ps.setString(3, l.base().account());
                ps.setString(4, l.base().party());
                ps.setBigDecimal(5, l.base().debit());
                ps.setBigDecimal(6, l.base().credit());
                ps.setString(7, voucherType);
                ps.setString(8, voucherNo);
                ps.setBoolean(9, reversal);
                ps.setString(10, remarks);
                ps.setString(11, currentUser());
                ps.setString(12, l.txn() == null ? null : l.txn().currency().getCurrencyCode());
                ps.setBigDecimal(13, l.txn() == null ? null : l.txn().debit());
                ps.setBigDecimal(14, l.txn() == null ? null : l.txn().credit());
                ps.setBigDecimal(15, l.rate());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void requireAccounts(Connection conn, List<Entry> lines) throws SQLException {
        if (registry.find(accountDoctype).isEmpty()) return;
        String table = io.astra.doctype.store.DocTables.of(registry.require(accountDoctype));
        for (String account : lines.stream().map(Entry::account).distinct().toList()) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM " + table + " WHERE doctype = ? AND name = ?")) {
                ps.setString(1, accountDoctype);
                ps.setString(2, account);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw DocValidationException.of("ledger.account.unknown", "account", account);
                }
            }
        }
    }

    /** Who a row says it was posted by. */
    public static String currentUser() {
        var request = Arc.container().requestContext().isActive() ? Arc.container().instance(TenantRequest.class).get() : null;
        return request != null && request.userId() != null ? request.userId() : "system";
    }

    private static Object nullable(String v) {
        return v == null || v.isBlank() ? null : v;
    }

    /** Rows as column name to value, dates as text. */
    public static List<Map<String, Object>> query(Connection conn, String sql, List<Object> params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                List<Map<String, Object>> out = new ArrayList<>();
                int n = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int c = 1; c <= n; c++) {
                        Object v = rs.getObject(c);
                        row.put(rs.getMetaData().getColumnLabel(c), v instanceof Date d ? d.toLocalDate().toString() : v);
                    }
                    out.add(row);
                }
                return out;
            }
        }
    }
}
