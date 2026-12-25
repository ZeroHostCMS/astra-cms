package io.astra.apps.pos;

import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.stock.Consumption;
import io.astra.spi.stock.Consumption.Change;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a line means for the stock, how amounts are split and how a book gets its name; prices are in {@link PricingCasesTest}. */
class PriceBookTest {

    private final Map<String, Document> groups = new HashMap<>();
    private final DocumentService docs = (DocumentService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DocumentService.class}, (proxy, method, args) -> {
        if (!method.getName().equals("get")) throw new UnsupportedOperationException(method.getName());
        assertEquals("ModifierGroup", args[0]);
        return Optional.ofNullable(groups.get((String) args[1]));
    });

    private PriceBook book() {
        groups.put("SIZE", group(List.of(Map.of("code", "M"), Map.of("code", "L", "size", "Large")), List.of()));
        groups.put("SUGAR", group(List.of(Map.of("code", "NONE")), List.of(Map.of("option", "NONE", "item", "SYRUP", "share", 0))));
        groups.put("EXTRA", group(List.of(Map.of("code", "SHOT"), Map.of("code", "LIGHT")), List.of(
                Map.of("option", "SHOT", "item", "COFFEE", "quantity", 9.5, "unit", "G"),
                Map.of("option", "LIGHT", "item", "MILK", "quantity", "-50", "unit", "ML"),
                Map.of("option", "LIGHT", "item", "SYRUP", "share", "0.5"))));
        return new MenuPriceBook("v1", Map.of("rules", 1, "tax_method", "Direct", "items", List.of(Map.of("code", "LATTE", "group", "COFFEE", "price", 45000)), "modifiers", List.of(
                modifier("SIZE", 1, "SIZE:M", "SIZE:L"), modifier("SUGAR", 1, "SUGAR:NONE"), modifier("EXTRA", 2, "EXTRA:SHOT", "EXTRA:LIGHT"))), docs);
    }

    private static Document group(List<Map<String, Object>> options, List<Map<String, Object>> effects) {
        return new Document("ModifierGroup", Map.of("options", options, "effects", effects));
    }

    private static Map<String, Object> modifier(String code, int max, String... options) {
        return Map.of("code", code, "min", 0, "max", max, "groups", List.of("COFFEE"), "options", List.of(options).stream().map(o -> Map.of("code", o, "price", 0)).toList());
    }

    private static Cart.Line latte(int qty, String... options) { return new Cart.Line("r1", "LATTE", qty, List.of(options)); }

    @Test
    void optionsBecomeASizeAndChangesOfIngredients() {
        assertEquals(new Consumption.Line("r1", "LATTE", "Large", BigDecimal.valueOf(2), List.of(
                        Change.toShare("SYRUP", BigDecimal.ZERO), Change.by("COFFEE", new BigDecimal("9.5"), "G"))),
                book().consumption(latte(2, "SIZE:L", "SUGAR:NONE", "EXTRA:SHOT")));
        assertEquals(new Consumption.Line("r1", "LATTE", null, BigDecimal.ONE, List.of(
                        Change.by("MILK", new BigDecimal("-50"), "ML"), Change.toShare("SYRUP", new BigDecimal("0.5")))),
                book().consumption(latte(1, "SIZE:M", "EXTRA:LIGHT")));
    }

    @Test
    void aLineThatHasNoPriceHasNoMeaningForTheStock() {
        for (Cart.Line line : List.of(latte(0), latte(1, "SIZE:XL"), latte(1, "SIZE:M", "SIZE:L"), new Cart.Line("r1", "MOCHA", 1, List.of()))) {
            assertThrows(PriceBookException.class, () -> book().consumption(line));
        }
    }

    @Test
    void aSplitGivesAwayEverythingAndNeverMoreThanALineCosts() {
        assertArrayEquals(new long[] {3333, 3333, 3334}, Amounts.split(10000, new long[] {10000, 10000, 10000}));
        assertArrayEquals(new long[] {0, 0}, Amounts.split(0, new long[] {0, 0}));
        for (long total = 0; total <= 60; total++) {
            long[] weights = {7, 0, 1, 40, 12};
            long[] shares = Amounts.split(total, weights);
            assertEquals(total, LongStream.of(shares).sum());
            for (int i = 0; i < shares.length; i++) assertTrue(shares[i] >= 0 && shares[i] <= weights[i], total + " " + i);
        }
        long most = Amounts.MAX;
        assertArrayEquals(new long[] {most / 2, most - most / 2}, Amounts.split(most, new long[] {most, most}));
    }

    @Test
    void theSameContentHasTheSameNameInWhateverOrderItsFieldsAre() {
        Map<String, Object> one = new LinkedHashMap<>(Map.of("a", 1));
        one.put("b", List.of("x", "y"));
        Map<String, Object> other = new LinkedHashMap<>(Map.of("b", List.of("x", "y")));
        other.put("a", 1L);
        assertEquals(PosPriceBookHook.digest(one), PosPriceBookHook.digest(other));
        assertEquals(32, PosPriceBookHook.digest(one).length());
        List<Object> different = List.of(Map.of("a", 1, "b", List.of("y", "x")), Map.of("a", "1", "b", List.of("x", "y")), Map.of("a", 1, "b", List.of("x\",\"y")),
                Map.of("a", 1, "b", List.of("x", "y\\")), Map.of("a", 1));
        for (Object content : different) assertNotEquals(PosPriceBookHook.digest(one), PosPriceBookHook.digest(content));
    }
}
