package io.astra.apps.stock;

import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.stock.Consumption;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** Turns sold lines into what leaves stock, by the active recipes. Amounts stay exact until each total is rounded once. */
@ApplicationScoped
public class RecipeExpander implements Consumption {

    private static final BigDecimal MAX_QTY = BigDecimal.TEN.pow(12);   // the stock ledger holds quantities below this

    @Inject DocumentService docs;

    @Override
    public Result of(List<Line> lines) {
        Set<String> rows = new HashSet<>();
        for (Line line : lines) {
            if (!rows.add(line.row())) throw new IllegalArgumentException("two lines have the row " + line.row());
        }
        Masters masters = new Masters();
        List<Use> uses = new ArrayList<>();
        Set<Gap> gaps = new LinkedHashSet<>();
        for (Line line : lines) new Expansion(line, masters, gaps).into(uses);
        return new Result(List.copyOf(uses), List.copyOf(gaps));
    }

    /** Items and recipes read during one call, each once: a receipt repeats the same drinks and all of them use milk. */
    private final class Masters {

        private final Map<String, Optional<Document>> items = new HashMap<>();
        private final Map<String, Map<String, Document>> recipes = new HashMap<>();

        Optional<Document> item(String code) { return items.computeIfAbsent(code, c -> docs.get("Item", c)); }

        /**
         * The recipe for a size, or else the one without a size. All sizes come from one query, which sees either the
         * recipe before a replacement or the one after it, never neither.
         */
        Optional<Document> recipe(String item, String size) {
            Map<String, Document> bySize = recipes.computeIfAbsent(item, i -> {
                Map<String, Document> found = new HashMap<>();
                docs.find(Recipes.DOCTYPE, Map.of("item", i, "active", "true"), Recipes.MAX_SIZES).forEach(r -> found.put(Recipes.size(r.getString("size")), r));
                return found;
            });
            Document own = bySize.get(Recipes.size(size));
            return Optional.ofNullable(own != null ? own : bySize.get(""));
        }
    }

    /** What one piece of a line takes, added up by item. */
    private static final class Expansion {

        private final Line line;
        private final Masters masters;
        private final Set<Gap> gaps;
        private final Map<String, Ratio> perPiece = new TreeMap<>();   // in the order of the item codes, which numbers the rows
        private final Map<String, BigDecimal> withWaste = new HashMap<>();

        Expansion(Line line, Masters masters, Set<Gap> gaps) {
            this.line = line;
            this.masters = masters;
            this.gaps = gaps;
            masters.item(line.item()).ifPresentOrElse(this::sold, () -> gap(line.item(), Reason.UNKNOWN_ITEM));
            line.changes().forEach(this::change);
        }

        private void sold(Document item) {
            if (Recipes.stocked(item)) {
                add(item.name(), Ratio.of(BigDecimal.ONE));
                return;
            }
            masters.recipe(item.name(), line.size()).ifPresentOrElse(recipe -> {
                for (Document.Row row : recipe.rows("ingredients")) withWaste.put(row.getString("item"), withWaste(row));
                made(recipe, BigDecimal.ONE);
            }, () -> gap(item.name(), Reason.NO_RECIPE));
        }

        private void change(Change change) {
            Document item = masters.item(change.item()).orElse(null);
            if (item == null) {
                gap(change.item(), Reason.UNKNOWN_ITEM);
                return;
            }
            Document recipe = Recipes.stocked(item) ? null : masters.recipe(item.name(), null).orElse(null);
            if (recipe == null && !Recipes.stocked(item)) {
                gap(item.name(), Reason.NO_RECIPE);
                return;
            }
            BigDecimal factor = Units.factor(item, change.unit()).orElse(null);
            if (factor == null) {
                gap(item.name(), Reason.UNKNOWN_UNIT);
                return;
            }
            BigDecimal qty = change.qty().multiply(factor);
            if (recipe != null) made(recipe, qty);
            else add(item.name(), Ratio.of(qty.multiply(withWaste.getOrDefault(item.name(), BigDecimal.ONE))));
        }

        /** Adds what {@code times} of the recipe's item are made of. */
        private void made(Document recipe, BigDecimal times) {
            BigDecimal yield = Recipes.number(recipe.get("yield"));
            for (Document.Row row : recipe.rows("ingredients")) {
                String code = row.getString("item");
                Document item = masters.item(code).orElse(null);
                if (item == null || !Recipes.stocked(item)) {
                    gap(code, item == null ? Reason.UNKNOWN_ITEM : Reason.NOT_STOCKED);
                    continue;
                }
                BigDecimal factor = Units.factor(item, row.getString("unit")).orElse(null);
                if (factor == null) {
                    gap(code, Reason.UNKNOWN_UNIT);
                    continue;
                }
                add(code, new Ratio(Recipes.number(row.get("quantity")).multiply(factor).multiply(withWaste(row)).multiply(times), yield));
            }
        }

        /** What is taken from stock for each unit that a recipe asks for. */
        private static BigDecimal withWaste(Document.Row row) {
            BigDecimal percent = Recipes.number(row.get("waste_percent"));
            return percent == null ? BigDecimal.ONE : BigDecimal.ONE.add(percent.movePointLeft(2));
        }

        private void add(String item, Ratio amount) { perPiece.merge(item, amount, Ratio::plus); }

        private void gap(String item, Reason reason) { gaps.add(new Gap(line.row(), item, reason)); }

        void into(List<Use> uses) {
            int number = 0;
            for (Map.Entry<String, Ratio> e : perPiece.entrySet()) {
                if (e.getValue().over().signum() <= 0) continue;   // left out, or more left out than there was
                BigDecimal qty = e.getValue().times(line.qty());
                if (qty.signum() == 0 || qty.compareTo(MAX_QTY) >= 0) {
                    gap(e.getKey(), Reason.OUT_OF_RANGE);
                    continue;
                }
                // The number holds no slash, so the last one tells where the line's row ends: no two rows are the same.
                uses.add(new Use(line.row() + "/" + ++number, line.row(), e.getKey(), qty, masters.item(e.getKey()).orElseThrow().getString("stock_unit")));
            }
        }
    }

    /** An exact amount: a third of a batch has no decimals to stop at, and three of them are the whole batch. */
    private record Ratio(BigDecimal over, BigDecimal under) {

        static Ratio of(BigDecimal amount) { return new Ratio(amount, BigDecimal.ONE); }

        Ratio plus(Ratio other) {
            if (under.compareTo(other.under) == 0) return new Ratio(over.add(other.over), under);
            return new Ratio(over.multiply(other.under).add(other.over.multiply(under)), under.multiply(other.under));
        }

        BigDecimal times(BigDecimal qty) { return over.multiply(qty).divide(under, Units.DECIMALS, RoundingMode.HALF_UP); }
    }
}
