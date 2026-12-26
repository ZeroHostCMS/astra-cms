package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.i18n.RetryLaterException;
import io.astra.spi.stock.Consumption;
import io.astra.spi.stock.StockLedger;
import io.astra.spi.stock.StockLedger.Movement;
import io.astra.spi.stock.StockLedger.Posted;
import io.astra.spi.tenant.TenantProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Moves what a receipt sells or gives back, and writes a PosSaleCost about it. The caller holds InventoryAccounts and the
 * shift. Whatever the stock ledger and the recipes say stays in that document: a cashier waits for the answer, and may
 * know neither what a drink is made of nor what it costs.
 */
@ApplicationScoped
class SaleStock {

    private static final Logger LOG = Logger.getLogger(SaleStock.class);

    /** The {@code stock_check} of a receipt that took all it should and has goods nobody tracks: no reason to look at its shift. */
    static final String UNTRACKED = "NoRecipe";

    /** Seconds after which it is worth sending a sale again. */
    private static final int RETRY_AFTER = 2;
    private static final int QUANTITY_DECIMALS = 6;

    /**
     * Refusals that mean somebody changed an item between reading it and posting. The change is committed when
     * the ledger notices it, so the next attempt reads the item as it is and fits.
     */
    private static final Set<String> CHANGED_MEANWHILE = Set.of("stock.item.unit", "stock.item.not-stocked", "stock.item.unknown");

    @Inject DocumentService docs;
    @Inject Consumption consumption;
    @Inject StockLedger ledger;
    @Inject Messages messages;
    @Inject TenantProfile tenant;

    /** What is written about one receipt. */
    private static final class Outcome {

        private final List<Map<String, Object>> rows = new ArrayList<>();
        private final List<Map<String, Object>> gaps = new ArrayList<>();
        private String refusal;
        private String account;   // of the warehouse at that moment; null as long as nothing moved
        private BigDecimal value = BigDecimal.ZERO;

        void gap(String line, String item, String reason, BigDecimal quantity, String unit) {
            Map<String, Object> gap = new LinkedHashMap<>(Map.of("line", line, "item", item, "reason", reason));
            if (quantity != null) gap.put("quantity", exact(quantity));
            if (unit != null) gap.put("unit", unit);
            gaps.add(gap);
        }

        /**
         * {@code NoRecipe} when nothing is missing but goods that the shop does not track, see {@link #untracked}. A receipt
         * from which anything else is missing as well is {@code Incomplete}.
         *
         * @param sold the item of each line of the receipt
         */
        String check(Map<String, String> sold) {
            if (refusal != null) return "Refused";
            if (gaps.isEmpty()) return "Complete";
            return gaps.stream().allMatch(g -> untracked(g, sold)) ? UNTRACKED : "Incomplete";
        }

        /**
         * Whether the gap is an item sold as it is, neither kept in stock nor with any recipe: nothing should have been taken.
         * What an option adds is another matter. Somebody entered it as an effect on the stock, so there something is wrong.
         */
        private static boolean untracked(Map<String, Object> gap, Map<String, String> sold) {
            return "NoRecipe".equals(gap.get("reason")) && gap.get("item").equals(sold.get(gap.get("line")));
        }
    }

    /** @param line the receipt's line that a movement belongs to */
    private record Move(String line, Movement movement) { }

    /**
     * Takes from stock what was sold.
     *
     * @param date of the movements: the one that the accounting of the sale will have
     * @return what the stock lost and on which account, or null when nothing moved
     */
    ShiftTotals.Cost take(Document sale, Document shift, Optional<PriceBook> book, LocalDate date) {
        Outcome outcome = new Outcome();
        List<Consumption.Line> lines = sale.rows("lines").stream().map(l -> sold(SaleForm.cartLine(l), book, outcome)).toList();
        Consumption.Result result = consumption.of(lines);
        for (Consumption.Gap gap : result.gaps()) outcome.gap(gap.line(), gap.item(), reason(gap.reason()), null, null);
        List<Consumption.Use> uses = result.uses();
        for (Consumption.Use use : uses.subList(Math.min(uses.size(), Pos.MAX_ROWS), uses.size())) {
            outcome.gap(use.line(), use.item(), "TooManyRows", use.qty(), use.unit());
        }
        String warehouse = shift.getString("warehouse");
        post(sale, shift, uses.stream().limit(Pos.MAX_ROWS).map(u -> new Move(u.line(), u.issuedFrom(warehouse))).toList(), date, outcome);
        write(sale, outcome);
        return outcome.account == null ? null : new ShiftTotals.Cost(outcome.account, outcome.value);
    }

    /** Brings goods back into the warehouse of the shift at the cost they left with. */
    void bringBack(Document sale, Document shift, Returns.Filled filled) {
        Outcome outcome = new Outcome();
        Document taken = docs.get(Pos.COST, filled.original().getString("receipt_number")).orElseThrow();
        String warehouse = shift.getString("warehouse");
        int decimals = tenant.baseCurrency().getDefaultFractionDigits();
        List<Move> moves = new ArrayList<>();
        Map<String, Optional<Document>> items = new HashMap<>();
        for (Returns.Pieces p : filled.pieces()) {
            if (!p.restock()) continue;
            int number = 0;
            for (Document.Row row : taken.rows("rows")) {
                if (!p.line().equals(row.getString("line"))) continue;
                BigDecimal qty = Pos.part(Pos.number(row.get("quantity")).negate(), p.before(), p.upTo(), p.sold(), QUANTITY_DECIMALS);
                BigDecimal value = Pos.part(Pos.number(row.get("value")).negate(), p.before(), p.upTo(), p.sold(), decimals);
                if (qty.signum() == 0) continue;   // less than the ledger can keep
                String item = row.getString("item");
                String unit = row.getString("unit");
                String reason = cannotComeBack(items.computeIfAbsent(item, i -> docs.get("Item", i)), unit);
                if (reason != null) outcome.gap(p.row(), item, reason, qty, unit);   // the ledger would refuse the other goods with it
                else moves.add(new Move(p.row(), Movement.receivedFor(p.row() + "/" + ++number, item, warehouse, qty, unit, value)));
            }
            for (Document.Row gap : taken.rows("gaps")) {   // it never left by this sale, so this return cannot bring it back
                if (!p.line().equals(gap.getString("line"))) continue;
                BigDecimal qty = Pos.number(gap.get("quantity"));
                outcome.gap(p.row(), gap.getString("item"), gap.getString("reason"),
                        qty == null ? null : Pos.part(qty, p.before(), p.upTo(), p.sold(), QUANTITY_DECIMALS), gap.getString("unit"));
            }
        }
        post(sale, shift, moves, LocalDate.parse(shift.getString("business_date")), outcome);
        if (outcome.rows.size() > Pos.MAX_ROWS) throw DocValidationException.of("pos.return.too-large", "field", "lines");
        write(sale, outcome);
    }

    /** Why the ledger would not take back what an item measured in {@code unit} once gave; null when it does. */
    private static String cannotComeBack(Optional<Document> item, String unit) {
        if (item.isEmpty()) return "UnknownItem";
        if (!Pos.yes(item.get().get("stocked"))) return "NotStocked";
        return unit.equals(item.get().getString("stock_unit")) ? null : "UnknownUnit";
    }

    /** What a line means for the stock. Without the book nobody knows what its options do, so the plain item is taken. */
    private static Consumption.Line sold(Cart.Line line, Optional<PriceBook> book, Outcome outcome) {
        if (book.isPresent()) {
            try {
                return book.get().consumption(line);
            } catch (PriceBookException refused) {
                // taken as if there were no book
            }
        }
        if (!line.options().isEmpty()) outcome.gap(line.row(), line.item(), "OptionsUnknown", null, null);
        return new Consumption.Line(line.row(), line.item(), null, BigDecimal.valueOf(line.qty()), List.of());
    }

    /**
     * Posts the movements. When the ledger refuses for a reason that another attempt cannot solve, the receipt is kept,
     * because the sale has happened, and all that did not move is written down.
     */
    private void post(Document sale, Document shift, List<Move> moves, LocalDate date, Outcome outcome) {
        if (moves.isEmpty()) return;
        Map<String, Move> byRow = new HashMap<>();
        for (Move m : moves) byRow.put(m.movement().row(), m);
        List<Posted> posted;
        try {
            posted = ledger.post(Pos.SALE, sale.name(), date, moves.stream().map(Move::movement).toList());
        } catch (DocValidationException refused) {
            if (refused.messages().stream().allMatch(m -> CHANGED_MEANWHILE.contains(m.code()))) throw later();
            outcome.refusal = refused.messages().stream().map(m -> messages.text(m, tenant.defaultLocale())).collect(Collectors.joining("\n"));
            for (Move m : moves) outcome.gap(m.line(), m.movement().item(), "Refused", m.movement().qty().abs(), m.movement().unit());
            return;
        }
        int decimals = tenant.baseCurrency().getDefaultFractionDigits();
        String account = inventoryAccount(shift.getString("warehouse"));
        outcome.account = account;
        for (Posted p : posted) {
            Move move = byRow.get(p.row());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("line", move.line());
            row.put("kind", p.kind() == StockLedger.Kind.REVALUATION ? "Revaluation" : "Movement");
            row.put("item", p.item());
            row.put("warehouse", p.warehouse());
            row.put("quantity", exact(p.qty()));
            row.put("unit", move.movement().unit());
            row.put("value", p.value().setScale(decimals, RoundingMode.UNNECESSARY));
            outcome.value = outcome.value.add(p.value());
            row.put("account", account);
            outcome.rows.add(row);
        }
    }

    /** The account that holds the value of the warehouse's stock. It stays that until the transaction ends: the accounts are held. */
    private String inventoryAccount(String warehouse) {
        Document accounts = docs.get(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME).orElseThrow();
        return accounts.rows("warehouses").stream().filter(r -> warehouse.equals(r.getString("warehouse"))).findFirst()
                .map(r -> r.getString("inventory_account")).orElseGet(() -> accounts.getString("inventory_account"));
    }

    private void write(Document sale, Outcome outcome) {
        if (outcome.gaps.size() > Pos.MAX_ROWS) {
            LOG.warnf("%s %s has %d gaps in stock; the first %d are kept", Pos.SALE, sale.name(), outcome.gaps.size(), Pos.MAX_ROWS);
        }
        Map<String, Object> cost = new LinkedHashMap<>();
        cost.put("receipt_number", sale.getString("receipt_number"));
        cost.put("sale", sale.name());
        cost.put("shift", sale.getString("shift"));
        cost.put("stock_check", outcome.check(sale.rows("lines").stream().collect(Collectors.toMap(Document.Row::id, l -> l.getString("item")))));
        if (outcome.refusal != null) cost.put("refusal", outcome.refusal);
        if (outcome.account != null) {
            cost.put("value", outcome.value.setScale(tenant.baseCurrency().getDefaultFractionDigits(), RoundingMode.UNNECESSARY));
            cost.put("account", outcome.account);
        }
        cost.put("rows", outcome.rows);
        cost.put("gaps", outcome.gaps.stream().limit(Pos.MAX_ROWS).toList());
        try {
            docs.insert(Pos.COST, cost, sale.owner());
        } catch (DocValidationException refused) {
            if (refused.messages().stream().anyMatch(m -> m.code().equals("doc.already-exists"))) {
                throw DocValidationException.of("pos.sale.receipt-number-taken", "field", "receipt_number", "number", sale.getString("receipt_number"));
            }
            // Only a changed DocType can do this, and only its repair helps. The device sets the sale aside and goes on.
            LOG.errorf("the cost of %s %s could not be written: %s", Pos.SALE, sale.name(), refused.getMessage());
            throw DocValidationException.of("pos.sale.not-saved");
        }
    }

    private static RetryLaterException later() { return new RetryLaterException(Message.of("pos.sale.busy"), RETRY_AFTER); }

    /** As text: a JSON number would be read back as a double and could lose digits that a return needs. */
    private static String exact(BigDecimal quantity) { return quantity.stripTrailingZeros().toPlainString(); }

    private static String reason(Consumption.Reason reason) {
        return switch (reason) {
            case UNKNOWN_ITEM -> "UnknownItem";
            case NO_RECIPE -> "NoRecipe";
            case NO_RECIPE_FOR_SIZE -> "NoRecipeForSize";
            case NOT_STOCKED -> "NotStocked";
            case UNKNOWN_UNIT -> "UnknownUnit";
            case OUT_OF_RANGE -> "OutOfRange";
        };
    }
}
