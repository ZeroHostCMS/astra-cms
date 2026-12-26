package io.astra.apps.pos;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the cases that every program pricing a cart must agree on. */
class PricingCasesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode FILE = read();

    private static JsonNode read() {
        try (InputStream in = PricingCasesTest.class.getResourceAsStream("/META-INF/astra/pos/pos-pricing-cases.json")) {
            return JSON.readTree(in);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @TestFactory
    Stream<DynamicTest> cases() {
        return StreamSupport.stream(FILE.get("cases").spliterator(), false).map(c -> DynamicTest.dynamicTest(c.get("name").asText(), () -> check(c)));
    }

    @Test
    void thereAreEnoughOfThem() {
        assertTrue(FILE.get("cases").size() >= 60, "only " + FILE.get("cases").size());
    }

    private static PriceBook book(String name, Object promotions) {
        Map<String, Object> content = new LinkedHashMap<>();
        FILE.get("books").get(name).properties().forEach(e -> content.put(e.getKey(), JSON.convertValue(e.getValue(), Object.class)));
        content.put("promotions", promotions);
        return new MenuPriceBook("test", content, null);
    }

    private static Map<String, Object> promotion(String name, String kind, Object... more) {
        Map<String, Object> out = new LinkedHashMap<>(Map.of("name", name, "kind", kind, "priority", 0));
        for (int i = 0; i < more.length; i += 2) out.put((String) more[i], more[i + 1]);
        return out;
    }

    /** Overlapping on purpose, all of one priority. */
    private static final List<Map<String, Object>> OFFERS = List.of(
            promotion("B1", "BuyGet", "buy", 2, "get", 1), promotion("B2", "BuyGet", "buy", 1, "get", 1, "groups", List.of("TEA")),
            promotion("P1", "PercentOff", "percent", "10"), promotion("P2", "PercentOff", "percent", "30", "items", List.of("BLACK", "LATTE")),
            promotion("A1", "AmountOff", "amount", 5000, "groups", List.of("TEA")),
            promotion("C1", "Combo", "amount", 59000, "combo", List.of(Map.of("item", "LATTE", "qty", 1), Map.of("item", "CROISSANT", "qty", 1))),
            promotion("C2", "Combo", "amount", 55000, "combo", List.of(Map.of("group", "COFFEE", "qty", 1), Map.of("group", "BAKERY", "qty", 1))));

    @Test
    void theOrderOfTheLinesChangesNeitherTheTotalNorTheTax() {
        List<String> items = List.of("LATTE", "ESPRESSO", "BLACK", "MILKTEA", "PEACHTEA", "CROISSANT", "CAKE", "WATER", "BREAD");
        Random random = new Random(42);
        int discounted = 0;
        for (int n = 0; n < 5000; n++) {
            List<Map<String, Object>> offers = new ArrayList<>(OFFERS);
            Collections.shuffle(offers, random);
            PriceBook book = book("cafe", offers.subList(0, 1 + random.nextInt(4)));
            List<Cart.Line> lines = new ArrayList<>();
            int size = 2 + random.nextInt(6);
            for (int i = 0; i < size; i++) {
                String item = items.get(random.nextInt(items.size()));
                boolean sized = !List.of("CAKE", "WATER", "BREAD").contains(item) && random.nextInt(3) == 0;
                lines.add(new Cart.Line("r" + i, item, 1 + random.nextInt(3), sized ? List.of(random.nextBoolean() ? "SIZE:S" : "SIZE:L") : List.of()));
            }
            LocalDateTime at = LocalDateTime.of(2026, 12, 25, 10, 0);
            Priced first = book.price(new Cart("S1", at, lines));
            if (first.discount() > 0) discounted++;
            for (int i = 0; i < 6; i++) {
                List<Cart.Line> other = new ArrayList<>(lines);
                Collections.shuffle(other, random);
                Priced again = book.price(new Cart("S1", at, other));
                assertEquals(List.of(first.total(), first.tax()), List.of(again.total(), again.tax()), () -> lines + " or " + other);
            }
        }
        assertTrue(discounted > 3000, "only " + discounted + " carts had a discount");
    }

    @Test
    void theLargestReceiptIsPricedQuickly() {
        List<Map<String, Object>> offers = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            offers.add(promotion("C" + i, "Combo", "amount", 50000 + i, "combo", List.of(Map.of("group", "COFFEE", "qty", 1), Map.of("group", "BAKERY", "qty", 1))));
        }
        List<Cart.Line> lines = new ArrayList<>();
        for (int i = 0; i < 200; i++) lines.add(new Cart.Line("r" + i, i % 2 == 0 ? "LATTE" : "CAKE", 1, List.of()));
        PriceBook book = book("cafe", offers);
        Cart cart = new Cart("S1", LocalDateTime.of(2026, 12, 25, 10, 0), lines);
        assertEquals(100 * 50000, assertTimeout(Duration.ofSeconds(5), () -> book.price(cart)).total());
    }

    private static void check(JsonNode c) {
        PriceBook book = book(c.get("book").asText(), JSON.convertValue(c.get("promotions"), Object.class));
        Cart cart = cart(c.get("cart"));
        if (c.has("refused")) {
            assertEquals(c.get("refused").asText(), assertThrows(PriceBookException.class, () -> book.price(cart)).reason().code());
            return;
        }
        Priced expected = priced(c.get("expected"));
        assertEquals(expected, book.price(cart));
        assertEquals(expected.total(), expected.lines().stream().mapToLong(Priced.Line::net).sum());
        assertEquals(expected.tax(), expected.lines().stream().mapToLong(Priced.Line::tax).sum());
    }

    private static Cart cart(JsonNode cart) {
        List<Cart.Line> lines = new ArrayList<>();
        for (JsonNode l : cart.get("lines")) {
            List<String> options = new ArrayList<>();
            l.get("options").forEach(o -> options.add(o.asText()));
            lines.add(new Cart.Line(l.get("row").asText(), l.get("item").asText(), l.get("qty").asInt(), options));
        }
        return new Cart(cart.get("store").asText(), LocalDateTime.parse(cart.get("at").asText()), lines);
    }

    private static Priced priced(JsonNode p) {
        List<Priced.Line> lines = new ArrayList<>();
        for (JsonNode l : p.get("lines")) {
            lines.add(new Priced.Line(l.get("row").asText(), l.get("unitPrice").longValue(), l.get("discount").longValue(), l.get("net").longValue(),
                    l.get("promotion").textValue(), l.get("taxRate").isNull() ? null : new BigDecimal(l.get("taxRate").asText()), l.get("tax").longValue()));
        }
        return new Priced(p.get("total").longValue(), p.get("discount").longValue(), p.get("tax").longValue(), lines);
    }
}
