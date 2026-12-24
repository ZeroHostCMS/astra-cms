package io.astra.apps.pos;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    private static void check(JsonNode c) {
        Map<String, Object> content = new LinkedHashMap<>();
        FILE.get("books").get(c.get("book").asText()).properties().forEach(e -> content.put(e.getKey(), JSON.convertValue(e.getValue(), Object.class)));
        content.put("promotions", JSON.convertValue(c.get("promotions"), Object.class));
        PriceBook book = new MenuPriceBook("test", content, null);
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
