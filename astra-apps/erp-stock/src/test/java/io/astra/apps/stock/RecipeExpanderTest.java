package io.astra.apps.stock;

import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.stock.Consumption.Change;
import io.astra.spi.stock.Consumption.Gap;
import io.astra.spi.stock.Consumption.Line;
import io.astra.spi.stock.Consumption.Reason;
import io.astra.spi.stock.Consumption.Result;
import io.astra.spi.stock.Consumption.Use;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The arithmetic of recipes, on documents held in memory. Every expected amount is worked out by hand. */
class RecipeExpanderTest {

    private final Map<String, Document> items = new HashMap<>();
    private final List<Document> recipes = new ArrayList<>();
    private final List<String> reads = new ArrayList<>();
    private final RecipeExpander expander = new RecipeExpander();

    @BeforeEach
    void menu() {
        expander.docs = (DocumentService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DocumentService.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "get" -> {
                    reads.add(args[0] + " " + args[1]);
                    return Optional.ofNullable(items.get((String) args[1]));
                }
                case "find" -> {
                    Map<?, ?> filters = (Map<?, ?>) args[1];
                    assertEquals("true", filters.get("active"));
                    assertEquals("1", filters.get("docstatus"));
                    reads.add(args[0] + " of " + filters.get("item"));
                    return recipes.stream().filter(r -> filters.get("item").equals(r.getString("item"))).toList();
                }
                default -> throw new UnsupportedOperationException(method.getName());
            }
        });
        item("MILK", true, "L", Map.of("ML", "0.001"));
        item("COFFEE", true, "KG", Map.of("G", "0.001"));
        item("SUGAR", true, "KG", Map.of("G", "0.001"));
        item("WATER", true, "BOTTLE", Map.of());
        item("LATTE", false, "CUP", Map.of());
        item("SHOT", false, "CUP", Map.of("DOUBLE", "2"));
        recipe("LATTE", "", "1", row("MILK", "200", "ML", "0"), row("COFFEE", "18", "G", "0"));
        recipe("SHOT", "", "1", row("COFFEE", "9", "G", "0"));
    }

    private void item(String code, boolean stocked, String unit, Map<String, String> units) {
        List<Map<String, Object>> rows = units.entrySet().stream().map(u -> Map.<String, Object>of("unit", u.getKey(), "factor", u.getValue())).toList();
        items.put(code, new Document("Item", Map.of("code", code, "stocked", stocked, "stock_unit", unit, "units", rows)).name(code));
    }

    private static Map<String, Object> row(String item, String qty, String unit, String waste) {
        return Map.of("item", item, "quantity", qty, "unit", unit, "waste_percent", waste);
    }

    @SafeVarargs
    private void recipe(String item, String size, String yield, Map<String, Object>... rows) {
        recipes.removeIf(r -> r.getString("item").equals(item) && r.getString("size").equals(size));
        recipes.add(new Document("Recipe", Map.of("item", item, "size", size, "yield", yield, "ingredients", List.of(rows))));
    }

    private static Line line(String item, String size, String qty, Change... changes) {
        return new Line("a", item, size, new BigDecimal(qty), List.of(changes));
    }

    private static Change change(String item, String qty, String unit) { return Change.by(item, new BigDecimal(qty), unit); }

    private static Change share(String item, String share) { return Change.toShare(item, new BigDecimal(share)); }

    /** Item → quantity and unit, after checking that nothing was left over. */
    private Map<String, String> uses(Line... lines) {
        Result result = expander.of(List.of(lines));
        assertEquals(List.of(), result.gaps());
        return byItem(result);
    }

    private static Map<String, String> byItem(Result result) {
        Map<String, String> out = new HashMap<>();
        for (Use u : result.uses()) out.put(u.item(), u.qty() + " " + u.unit());
        return out;
    }

    @Test
    void aRecipeIsMultipliedByWhatWasSold() {
        assertEquals(Map.of("MILK", "0.600000 L", "COFFEE", "0.054000 KG"), uses(line("LATTE", null, "3")));
    }

    @Test
    void aStockedItemConsumesItselfEvenWithARecipe() {
        recipe("WATER", "", "1", row("SUGAR", "1", "G", "0"));
        assertEquals(Map.of("WATER", "2.000000 BOTTLE", "SUGAR", "0.010000 KG"), uses(line("WATER", null, "2", change("SUGAR", "5", "G"))));
    }

    @Test
    void anExtraWithARecipeAddsWhatItIsMadeOf() {
        // 18 g and a shot of 9 g; a double counts two
        assertEquals(Map.of("MILK", "0.200000 L", "COFFEE", "0.027000 KG"), uses(line("LATTE", null, "1", change("SHOT", "1", "CUP"))));
        assertEquals(Map.of("MILK", "0.200000 L", "COFFEE", "0.036000 KG"), uses(line("LATTE", null, "1", change("SHOT", "1", "DOUBLE"))));
        assertEquals(Map.of("MILK", "0.200000 L", "COFFEE", "0.009000 KG"), uses(line("LATTE", null, "1", change("SHOT", "-1", "CUP"))));
    }

    @Test
    void anExtraIgnoresTheSizeOfTheDrink() {
        recipe("SHOT", "L", "1", row("COFFEE", "100", "G", "0"));
        assertEquals("0.027000 KG", uses(line("LATTE", "L", "1", change("SHOT", "1", "CUP"))).get("COFFEE"));
    }

    @Test
    void aSizeWithoutARecipeUsesTheOneWithoutASize() {
        recipe("LATTE", "L", "1", row("MILK", "300", "ML", "0"));
        assertEquals(Map.of("MILK", "0.300000 L"), uses(line("LATTE", " L ", "1")));
        assertEquals("0.200000 L", uses(line("LATTE", "M", "1")).get("MILK"));
        assertEquals("0.200000 L", uses(line("LATTE", " ", "1")).get("MILK"));
        recipes.removeIf(r -> r.getString("size").isEmpty());
        assertEquals(List.of(new Gap("a", "LATTE", Reason.NO_RECIPE_FOR_SIZE)), expander.of(List.of(line("LATTE", "M", "1"))).gaps());
        recipes.clear();
        assertEquals(List.of(new Gap("a", "LATTE", Reason.NO_RECIPE)), expander.of(List.of(line("LATTE", "M", "1"))).gaps());
    }

    @Test
    void wasteIsAddedToTheQuantity() {
        recipe("LATTE", "", "1", row("MILK", "200", "ML", "5"), row("SUGAR", "10", "G", "10"));
        assertEquals(Map.of("MILK", "0.210000 L", "SUGAR", "0.011000 KG"), uses(line("LATTE", null, "1")));
        // What is left out or added is wasted at the recipe's percentage, so "no sugar" leaves none and half leaves half
        assertEquals(Map.of("MILK", "0.210000 L"), uses(line("LATTE", null, "1", change("SUGAR", "-10", "G"))));
        assertEquals("0.005500 KG", uses(line("LATTE", null, "1", change("SUGAR", "-5", "G"))).get("SUGAR"));
        assertEquals("0.315000 L", uses(line("LATTE", null, "1", change("MILK", "100", "ML"))).get("MILK"));
        // The recipe of the extra has its own waste: 200 ml with 5 %, and 100 ml with 50 %
        recipe("SHOT", "", "1", row("MILK", "100", "ML", "50"));
        assertEquals("0.360000 L", uses(line("LATTE", null, "1", change("SHOT", "1", "CUP"))).get("MILK"));
    }

    @Test
    void aShareFollowsTheSizeAndLeavesExtrasAlone() {
        recipe("LATTE", "", "1", row("SUGAR", "10", "G", "0"));
        recipe("LATTE", "L", "1", row("SUGAR", "15", "G", "0"));
        recipe("SHOT", "", "1", row("SUGAR", "8", "G", "0"));
        assertEquals(Map.of(), uses(line("LATTE", "L", "1", share("SUGAR", "0"))));
        assertEquals(Map.of("SUGAR", "0.008000 KG"), uses(line("LATTE", null, "1", share("SUGAR", "0"), change("SHOT", "1", "CUP"))));
        assertEquals(Map.of("SUGAR", "0.005000 KG"), uses(line("LATTE", null, "1", share("SUGAR", "0.5"))));
        assertEquals(Map.of("SUGAR", "0.007500 KG"), uses(line("LATTE", "L", "1", share("SUGAR", "0.5"))));
        assertEquals(Map.of("SUGAR", "0.030000 KG"), uses(line("LATTE", "L", "2", share("SUGAR", "1.0"))));
        assertEquals(Map.of("SUGAR", "0.022500 KG"), uses(line("LATTE", "L", "1", share("SUGAR", "1.5"))));
        // The share does not reach into the extra: half of 10 g, and 8 g
        assertEquals(Map.of("SUGAR", "0.013000 KG"), uses(line("LATTE", null, "1", change("SHOT", "1", "CUP"), share("SUGAR", "0.5"))));
    }

    @Test
    void takingAwayStopsAtTheDrinksOwnQuantity() {
        recipe("LATTE", "", "1", row("SUGAR", "10", "G", "0"));
        recipe("SHOT", "", "1", row("SUGAR", "8", "G", "0"));
        for (String less : List.of("-10", "-15", "-1000")) {
            assertEquals(Map.of("SUGAR", "0.008000 KG"), uses(line("LATTE", null, "1", change("SUGAR", less, "G"), change("SHOT", "1", "CUP"))));
            assertEquals(Map.of("SUGAR", "0.008000 KG"), uses(line("LATTE", null, "1", change("SUGAR", "8", "G"), change("SUGAR", less, "G"))));
        }
        assertEquals(Map.of("SUGAR", "0.012000 KG"), uses(line("LATTE", null, "1", change("SUGAR", "-6", "G"), change("SHOT", "1", "CUP"))));
    }

    @Test
    void sharesComeBeforeQuantitiesAndAreMultiplied() {
        recipe("LATTE", "", "1", row("SUGAR", "10", "G", "10"));
        // Half of 10 g, less 2 g, plus 4 g: 7 g with 10 % waste, in whatever order the changes are listed
        List<Change> changes = List.of(share("SUGAR", "0.5"), change("SUGAR", "-2", "G"), change("SUGAR", "4", "G"));
        assertEquals("0.007700 KG", uses(line("LATTE", null, "1", changes.toArray(Change[]::new))).get("SUGAR"));
        assertEquals("0.007700 KG", uses(line("LATTE", null, "1", changes.reversed().toArray(Change[]::new))).get("SUGAR"));
        assertEquals("0.002750 KG", uses(line("LATTE", null, "1", share("SUGAR", "0.5"), share("SUGAR", "0.5"))).get("SUGAR"));
        assertEquals(Map.of(), uses(line("LATTE", null, "1", share("SUGAR", "0"), share("SUGAR", "2"))));
    }

    @Test
    void aShareOfWhatTheRecipeDoesNotContainChangesNothing() {
        assertEquals(Map.of("MILK", "0.200000 L", "COFFEE", "0.018000 KG"), uses(line("LATTE", null, "1", share("SUGAR", "0"), share("NOTHING", "2"))));
        assertEquals(Map.of("WATER", "1.000000 BOTTLE"), uses(line("WATER", null, "1", share("SUGAR", "0"), share("WATER", "0"))));
        // What is left out cannot be missing, whatever became of its unit
        recipe("LATTE", "", "1", row("MILK", "200", "ML", "0"), row("SUGAR", "1", "SPOON", "0"));
        assertEquals(Map.of("MILK", "0.200000 L"), uses(line("LATTE", null, "1", share("SUGAR", "0"))));
    }

    @Test
    void aChangeHasAQuantityOrAShareAndNoShareIsBelowZero() {
        assertThrows(IllegalArgumentException.class, () -> share("SUGAR", "-0.5"));
        assertThrows(IllegalArgumentException.class, () -> new Change("SUGAR", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new Change("SUGAR", BigDecimal.ONE, "G", BigDecimal.ONE));
    }

    @Test
    void oneSizeCanBeSpelledInSeveralWays() {
        recipe("LATTE", "l", "1", row("MILK", "300", "ML", "0"));
        recipe("LATTE", "Lo\u031b\u0301n", "1", row("MILK", "400", "ML", "0"));   // every accent a character of its own
        recipe("LATTE", "mini", "1", row("MILK", "50", "ML", "0"));
        Locale before = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"));   // where the capital of i is not I
            assertEquals("0.300000 L", uses(line("LATTE", " L", "1")).get("MILK"));
            assertEquals("0.400000 L", uses(line("LATTE", "L\u1edaN", "1")).get("MILK"));
            assertEquals("0.050000 L", uses(line("LATTE", "MINI", "1")).get("MILK"));
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    void differentDrinksReadEachMasterOnce() {
        List<Line> lines = new ArrayList<>();
        for (int i = 0; i < 42; i++) item("I" + i, true, "KG", Map.of("G", "0.001"));
        for (int i = 0; i < 50; i++) {
            item("D" + i, false, "CUP", Map.of());
            recipe("D" + i, "", "1", row("I" + i % 42, "1", "G", "0"), row("I" + (i + 1) % 42, "1", "G", "0"), row("I" + (i + 2) % 42, "1", "G", "0"));
            lines.add(new Line("r" + i, "D" + i, null, BigDecimal.ONE, List.of()));
        }
        assertEquals(150, expander.of(lines).uses().size());
        assertEquals(142, reads.size());   // 50 drinks, their recipes and 42 ingredients
        assertEquals(142, new HashSet<>(reads).size());
    }

    @Test
    void theNewestOfTwoRecipesForOneSizeCounts() {
        recipe("LATTE", "L", "1", row("MILK", "300", "ML", "0"));   // listed first, as the store lists the newest
        recipe("LATTE", "l", "1", row("MILK", "200", "ML", "0"));
        assertEquals("0.300000 L", uses(line("LATTE", "L", "1")).get("MILK"));
    }

    @Test
    void neverTakesLessThanNothing() {
        assertEquals(Map.of("MILK", "0.200000 L"), uses(line("LATTE", null, "1", change("COFFEE", "-500", "G"))));
        assertEquals(Map.of("MILK", "0.200000 L", "COFFEE", "0.018000 KG"), uses(line("LATTE", null, "1", change("SUGAR", "-5", "G"))));
        assertEquals(Map.of(), uses(line("LATTE", null, "1", change("COFFEE", "-18", "G"), change("MILK", "-0.2", "L"))));
    }

    @Test
    void aBatchIsDividedAndRoundedOnlyOnceAtTheEnd() {
        recipe("LATTE", "", "3", row("MILK", "1", "L", "0"));
        assertEquals("0.333333 L", uses(line("LATTE", null, "1")).get("MILK"));
        assertEquals("1.000000 L", uses(line("LATTE", null, "3")).get("MILK"));   // not 0.999999
        // A third and a seventh: 10/21 of a litre, times 21
        recipe("SHOT", "", "7", row("MILK", "1", "L", "0"));
        assertEquals("10.000000 L", uses(line("LATTE", null, "21", change("SHOT", "1", "CUP"))).get("MILK"));
        // 0.0000015 / 3 is exactly half of the last decimal, and goes up
        recipe("LATTE", "", "3", row("MILK", "0.0000015", "L", "0"));
        assertEquals("0.000001 L", uses(line("LATTE", null, "1")).get("MILK"));
    }

    @Test
    void whatCannotBeTakenIsReportedAndTheRestIsTaken() {
        recipe("LATTE", "", "1", row("MILK", "200", "CARTON", "0"), row("COFFEE", "18", "G", "0"), row("WATER", "1", "BOTTLE", "0"), row("GONE", "1", "G", "0"));
        item("WATER", false, "BOTTLE", Map.of());
        item("CUP", false, "CUP", Map.of());
        Result result = expander.of(List.of(
                line("LATTE", null, "1", change("SUGAR", "1", "SPOON"), change("SUGAR", "1", null), change("NOTHING", "1", "G"), change("CUP", "1", "CUP")),
                new Line("b", "NOTHING", null, BigDecimal.ONE, List.of()),
                new Line("c", "CUP", null, BigDecimal.ONE, List.of(change("SUGAR", "1", "G")))));
        assertEquals(List.of(new Gap("a", "MILK", Reason.UNKNOWN_UNIT), new Gap("a", "WATER", Reason.NOT_STOCKED), new Gap("a", "GONE", Reason.UNKNOWN_ITEM),
                new Gap("a", "SUGAR", Reason.UNKNOWN_UNIT), new Gap("a", "NOTHING", Reason.UNKNOWN_ITEM), new Gap("a", "CUP", Reason.NO_RECIPE),
                new Gap("b", "NOTHING", Reason.UNKNOWN_ITEM), new Gap("c", "CUP", Reason.NO_RECIPE)), result.gaps());
        assertEquals(Map.of("COFFEE", "0.018000 KG", "SUGAR", "0.001000 KG"), byItem(result));
    }

    @Test
    void whatTheLedgerCannotHoldIsReported() {
        recipe("LATTE", "", "1", row("MILK", "0.0004", "ML", "0"), row("COFFEE", "99999999999999", "KG", "0"), row("SUGAR", "1", "G", "0"));
        Result result = expander.of(List.of(line("LATTE", null, "1")));
        assertEquals(Map.of("SUGAR", "0.001000 KG"), byItem(result));
        assertEquals(List.of(new Gap("a", "COFFEE", Reason.OUT_OF_RANGE), new Gap("a", "MILK", Reason.OUT_OF_RANGE)), result.gaps());
    }

    @Test
    void rowsAreUniqueStableAndShort() {
        List<Line> lines = List.of(new Line("a", "LATTE", null, BigDecimal.ONE, List.of()), new Line("a/1", "LATTE", null, BigDecimal.ONE, List.of()));
        List<String> rows = expander.of(lines).uses().stream().map(Use::row).toList();
        assertEquals(List.of("a/1", "a/2", "a/1/1", "a/1/2"), rows);
        assertEquals(rows, expander.of(lines).uses().stream().map(Use::row).toList());
        assertThrows(IllegalArgumentException.class, () -> expander.of(List.of(lines.getFirst(), lines.getFirst())));
        assertThrows(IllegalArgumentException.class, () -> line("LATTE", null, "0"));
    }

    @Test
    void aLongReceiptReadsEachItemAndItsRecipesOnce() {
        for (String size : List.of("S", "M", "L")) recipe("LATTE", size, "1", row("MILK", "100", "ML", "0"));
        List<Line> lines = IntStream.range(0, 50).mapToObj(i -> new Line("r" + i, "LATTE", List.of("S", "M", "L", "XL").get(i % 4), BigDecimal.ONE,
                List.of(change("SHOT", "1", "CUP"), change("SUGAR", "5", "G")))).toList();
        // Milk, coffee and sugar for each line; the rows of all lines are different
        assertEquals(150, new HashSet<>(expander.of(lines).uses().stream().map(Use::row).toList()).size());
        assertEquals(List.of("Item COFFEE", "Item LATTE", "Item MILK", "Item SHOT", "Item SUGAR", "Recipe of LATTE", "Recipe of SHOT"), reads.stream().sorted().toList());
    }
}
