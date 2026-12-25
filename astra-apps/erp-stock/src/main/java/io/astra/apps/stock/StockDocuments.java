package io.astra.apps.stock;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.ledger.GeneralLedger.Entry;
import io.astra.spi.stock.StockLedger;
import io.astra.spi.stock.StockLedger.Kind;
import io.astra.spi.stock.StockLedger.Posted;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What the documents that move stock have in common: reading their rows, and keeping the general ledger equal to the stock.
 *
 * <p><b>Order.</b> A document holds the InventoryAccounts first, then posts its stock once, then the general ledger. All
 * take them in this order and whoever changes the accounts needs nothing after them, so none of them deadlock.
 */
@ApplicationScoped
class StockDocuments {

    @Inject DocumentService docs;
    @Inject StockLedger stock;
    @Inject GeneralLedger ledger;
    @Inject BusinessClock clock;
    @Inject Messages messages;
    @Inject TenantProfile tenant;

    /**
     * One usable row of a document.
     *
     * @param at       what goes before a field's name in an error
     * @param qty      as entered
     * @param stockQty in {@code unit}, the item's stock unit
     */
    record Line(Document.Row row, String at, String item, BigDecimal qty, BigDecimal stockQty, String unit) { }

    // --- Reading ---

    /** Refuses what is no date. An empty one stays empty: a draft that waits is dated when it is submitted. */
    void checkDate(Document doc, List<Message> errors) {
        if (blank(doc.get("posting_date"))) return;
        try {
            date(doc);
        } catch (DateTimeParseException e) {
            errors.add(Message.of("stock.document.date-invalid", "field", "posting_date", "value", doc.getString("posting_date")));
        }
    }

    private static LocalDate date(Document doc) { return LocalDate.parse(doc.getString("posting_date")); }

    /** The date to post on, written down where none was given: the tenant's today. */
    LocalDate dateToPost(Document doc) { return blank(doc.get("posting_date")) ? today(doc) : date(doc); }

    /** Dates the document today. */
    LocalDate today(Document doc) {
        LocalDate today = clock.today();
        doc.set("posting_date", today.toString());
        return today;
    }

    /**
     * The rows of {@code items} in stock units. Reports every row that cannot be read, so without a new error there is one
     * line per row.
     *
     * @param qtyField the field with the quantity
     * @param zero     whether the quantity may be zero
     */
    List<Line> lines(Document doc, String qtyField, boolean zero, List<Message> errors) {
        List<Document.Row> rows = doc.rows("items");
        if (rows.isEmpty()) errors.add(Message.of("doctype.field.required", "field", "items"));
        Map<String, Document> items = docs.getAll("Item", rows.stream().map(r -> r.getString("item")).filter(Objects::nonNull).toList());
        Set<String> units = Stream.concat(rows.stream().map(r -> r.getString("unit")), items.values().stream().map(i -> i.getString("stock_unit")))
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Set<String> fractional = docs.getAll("UoM", units).values().stream().filter(u -> "true".equals(u.getString("allow_fractions")))
                .map(Document::name).collect(Collectors.toSet());
        List<Line> out = new ArrayList<>();
        int i = 0;
        for (Document.Row row : rows) {
            String at = "items[" + i++ + "].";
            int before = errors.size();
            for (String field : List.of("item", qtyField, "unit")) {
                if (blank(row.get(field))) errors.add(Message.of("doctype.field.required", "field", at + field));
            }
            if (errors.size() > before) continue;
            String name = row.getString("item");
            Document item = items.get(name);
            if (item == null) {
                errors.add(Message.of("doc.link.not-found", "field", at + "item", "doctype", "Item", "target", name));
                continue;
            }
            if (!"true".equals(item.getString("stocked"))) {
                errors.add(Message.of("stock.item.not-stocked", "field", at + "item", "item", name));
                continue;
            }
            String unit = row.getString("unit");
            BigDecimal factor = Units.factor(item, unit).orElse(null);
            if (factor == null) {
                errors.add(Message.of("stock.document.unit-unknown", "field", at + "unit", "item", name, "unit", unit, "units",
                        Stream.concat(Stream.of(item.getString("stock_unit")), item.rows("units").stream().map(u -> u.getString("unit"))).toList()));
                continue;
            }
            BigDecimal qty = number(row.get(qtyField));
            if (qty.signum() < 0 || qty.signum() == 0 && !zero || decimals(qty) > Units.DECIMALS) {
                errors.add(Message.of(zero ? "stock.document.count-invalid" : "stock.document.qty-invalid", "field", at + qtyField, "digits", Units.DECIMALS));
                continue;
            }
            BigDecimal stockQty = Units.inStockUnits(qty, factor);
            String stockUnit = item.getString("stock_unit");
            if (decimals(qty) > 0 && !fractional.contains(unit)) {
                errors.add(Message.of("stock.document.qty-not-whole", "field", at + qtyField, "unit", unit));
            } else if (decimals(stockQty) > 0 && !fractional.contains(stockUnit)) {
                errors.add(Message.of("stock.document.stock-qty-not-whole", "field", at + qtyField, "qty", plain(stockQty), "unit", stockUnit));
            } else if (stockQty.signum() == 0 && qty.signum() > 0) {
                errors.add(Message.of("stock.document.qty-too-small", "field", at + qtyField, "unit", stockUnit));
            } else {
                out.add(new Line(row, at, name, qty, stockQty, stockUnit));
            }
        }
        return out;
    }

    // --- Posting ---

    /** The accounts to post to, which cannot change any more until this transaction ends. */
    InventoryAccounts accounts() { return accountsIfSet().orElseThrow(() -> DocValidationException.of("stock.accounts.missing")); }

    /** As {@link #accounts}; empty when the tenant has not set them yet. */
    Optional<InventoryAccounts> accountsIfSet() {
        if (docs.get(InventoryAccounts.DOCTYPE, InventoryAccounts.NAME).isEmpty()) return Optional.empty();
        docs.lock(InventoryAccounts.DOCTYPE, InventoryAccounts.NAME, LockMode.SHARED);
        return docs.get(InventoryAccounts.DOCTYPE, InventoryAccounts.NAME).map(InventoryAccounts::of);   // what it says now, after waiting
    }

    /** One voucher of the general ledger: every change of value once on an inventory account and once opposite it. */
    static final class Voucher {

        private final Map<String, BigDecimal> balances = new TreeMap<>();

        /** @param amount what {@code inventory} gains; below zero what it loses */
        void move(String inventory, String opposite, BigDecimal amount) {
            balances.merge(inventory, amount, BigDecimal::add);
            balances.merge(opposite, amount.negate(), BigDecimal::add);
        }

        private List<Entry> entries() {
            return balances.entrySet().stream().filter(e -> e.getValue().signum() != 0)
                    .map(e -> e.getValue().signum() > 0 ? Entry.debit(e.getKey(), null, e.getValue()) : Entry.credit(e.getKey(), null, e.getValue().negate())).toList();
        }
    }

    /** Posts a voucher under the document's name; one that moves no value posts nothing. */
    void post(Document doc, LocalDate date, Voucher voucher, Message remarks) {
        ledger.post(doc.doctype(), doc.name(), date, voucher.entries(), messages.text(remarks, tenant.defaultLocale()));
    }

    /**
     * Takes a document back in both ledgers. The general ledger mirrors what the document posted, on the accounts it posted
     * to. A second posting of the same voucher follows with what is only known now: corrections of the stock's value, and,
     * for a warehouse that was given another inventory account meanwhile, the value that came back to it on the old one.
     *
     * <p>Refused when an account opposite the inventory has become an inventory account: its mirror entry would be value
     * without stock.
     *
     * @param posted   the inventory account of each warehouse when the document was submitted
     * @param opposite the read-only fields with the other accounts it posted to
     */
    void cancel(Document doc, Map<String, String> posted, List<String> opposite) {
        InventoryAccounts accounts = accounts();
        List<Message> errors = new ArrayList<>();
        for (String field : opposite) {
            String account = doc.getString(field);
            if (!blank(account) && accounts.holdsStock(account)) errors.add(Message.of("stock.document.cancel-into-inventory", "field", field, "account", account, "voucher", doc.name()));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        List<Posted> rows = stock.reverse(doc.doctype(), doc.name());
        ledger.reverse(doc.doctype(), doc.name());
        Voucher voucher = new Voucher();
        for (Posted p : rows) {
            String inventory = accounts.of(p.warehouse());
            voucher.move(inventory, p.kind() == Kind.REVALUATION ? accounts.costOfGoodsSold() : posted.get(p.warehouse()), p.value());
        }
        post(doc, clock.today(), voucher, Message.of("stock.ledger.cancelled", "voucher", doc.name()));
    }

    // --- Values ---

    static boolean blank(Object v) { return v == null || v.toString().isBlank(); }

    /** A Float field that is not blank; the kernel has checked that it holds a number. */
    static BigDecimal number(Object v) { return new BigDecimal(v.toString().trim()); }

    static int decimals(BigDecimal v) { return Math.max(0, v.stripTrailingZeros().scale()); }

    /** A quantity as a person would write it. */
    static BigDecimal shown(BigDecimal qty) { return qty.setScale(decimals(qty), RoundingMode.UNNECESSARY); }

    static String plain(BigDecimal qty) { return shown(qty).toPlainString(); }

    /** What values are posted in. Asked once per document: inside a transaction every answer may be a query of its own. */
    Currency currency() { return tenant.baseCurrency(); }

    /** A posted value with the decimals of its currency. */
    static BigDecimal amount(BigDecimal value, Currency currency) { return value.setScale(currency.getDefaultFractionDigits(), RoundingMode.UNNECESSARY); }
}
