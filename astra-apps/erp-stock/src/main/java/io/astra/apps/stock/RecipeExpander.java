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
            Map<String, Document> bySize = bySize(item);
            Document own = bySize.get(Recipes.sizeKey(size));
            return Optional.ofNullable(own != null ? own : bySize.get(""));
        }

        /** Why {@link #recipe} found none: nobody wrote one, or only for other sizes. */
        Reason noRecipe(String item) { return bySize(item).isEmpty() ? Reason.NO_RECIPE : Reason.NO_RECIPE_FOR_SIZE; }

        private Map<String, Document> bySize(String item) {
            return recipes.computeIfAbsent(item, i -> {
                Map<String, Document> found = new HashMap<>();
                // newest first, so of two sizes that differ only in spelling the latest recipe counts
                Recipes.active(docs, i).forEach(r -> found.putIfAbsent(Recipes.sizeKey(r.getString("size")), r));
                return found;
            });
        }
    }

    /** What one piece of a line takes, by item: its own quantities, which changes can reduce to nothing, and what is added to them. */
    private static final class Expansion {

        private final Line line;
        private final Masters masters;
        private final Set<Gap> gaps;
        private final Map<String, Ratio> own = new HashMap<>();
        private final Map<String, Ratio> added = new HashMap<>();
        private final Map<String, BigDecimal> shares = new HashMap<>();
        private final Map<String, BigDecimal> withWaste = new HashMap<>();

        Expansion(Line line, Masters masters, Set<Gap> gaps) {
            this.line = line;
            this.masters = masters;
            this.gaps = gaps;
            for (Change change : line.changes()) {
                if (change.share() != null) shares.merge(change.item(), change.share(), BigDecimal::multiply);
            }
            masters.item(line.item()).ifPresentOrElse(this::sold, () -> gap(line.item(), Reason.UNKNOWN_ITEM));
            line.changes().stream().filter(c -> c.qty() != null).forEach(this::change);
        }

        private void sold(Document item) {
            if (Recipes.stocked(item)) {
                own.put(item.name(), Ratio.of(BigDecimal.ONE));
                return;
            }
            masters.recipe(item.name(), line.size()).ifPresentOrElse(recipe -> {
                for (Document.Row row : recipe.rows("ingredients")) withWaste.put(row.getString("item"), withWaste(row));
                made(recipe, BigDecimal.ONE, shares, own);
            }, () -> gap(item.name(), masters.noRecipe(item.name())));
        }

        private void change(Change change) {
            Document item = masters.item(change.item()).orElse(null);
            if (item == null) {
                gap(change.item(), Reason.UNKNOWN_ITEM);
                return;
            }
            Document recipe = Recipes.stocked(item) ? null : masters.recipe(item.name(), null).orElse(null);
            if (recipe == null && !Recipes.stocked(item)) {
                gap(item.name(), masters.noRecipe(item.name()));
                return;
            }
            BigDecimal factor = Units.factor(item, change.unit()).orElse(null);
            if (factor == null) {
                gap(item.name(), Reason.UNKNOWN_UNIT);
                return;
            }
            BigDecimal qty = change.qty().multiply(factor);
            Map<String, Ratio> into = qty.signum() < 0 ? own : added;
            if (recipe != null) made(recipe, qty, Map.of(), into);
            else into.merge(item.name(), Ratio.of(qty.multiply(withWaste.getOrDefault(item.name(), BigDecimal.ONE))), Ratio::plus);
        }

        /** Adds what {@code times} of the recipe's item are made of, each ingredient at its share. */
        private void made(Document recipe, BigDecimal times, Map<String, BigDecimal> shares, Map<String, Ratio> into) {
            BigDecimal yield = Recipes.number(recipe.get("yield"));
            for (Document.Row row : recipe.rows("ingredients")) {
                String code = row.getString("item");
                BigDecimal share = shares.getOrDefault(code, BigDecimal.ONE);
                if (share.signum() == 0) continue;   // nothing is wanted, so nothing can be missing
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
                into.merge(code, new Ratio(Recipes.number(row.get("quantity")).multiply(factor).multiply(withWaste(row)).multiply(times).multiply(share), yield), Ratio::plus);
            }
        }

        /** What is taken from stock for each unit that a recipe asks for. */
        private static BigDecimal withWaste(Document.Row row) {
            BigDecimal percent = Recipes.number(row.get("waste_percent"));
            return percent == null ? BigDecimal.ONE : BigDecimal.ONE.add(percent.movePointLeft(2));
        }

        private void gap(String item, Reason reason) { gaps.add(new Gap(line.row(), item, reason)); }

        void into(List<Use> uses) {
            Map<String, Ratio> perPiece = new TreeMap<>(added);   // in the order of the item codes, which numbers the rows
            own.forEach((item, amount) -> {
                if (amount.over().signum() > 0) perPiece.merge(item, amount, Ratio::plus);
            });
            int number = 0;
            for (Map.Entry<String, Ratio> e : perPiece.entrySet()) {
                if (e.getValue().over().signum() == 0) continue;   // an extra of nothing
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
