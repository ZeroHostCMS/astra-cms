package io.astra.apps.pos;

import io.astra.spi.i18n.Message;
import io.astra.spi.stock.Consumption;
import io.astra.spi.stock.Consumption.Change;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Qualifier;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test-only: small price books, so that sales can be tested without a menu. Book {@code fake-1} has no promotions,
 * {@code fake-2} takes 10 % off every latte, and {@code fake-rules} was made for price rules that nobody here knows. The
 * qualifier keeps them out of the way of whoever injects the real books.
 */
@ApplicationScoped
@FakePriceBooks.Fake
public class FakePriceBooks implements PriceBooks {

    @Qualifier
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Fake { }

    private static final Map<String, Long> ITEMS = Map.of("LATTE", 45_000L, "WATER", 10_000L, "TEA", 20_000L);
    private static final Map<String, Long> OPTIONS = Map.of("SIZE:M", 0L, "SIZE:L", 10_000L, "SUGAR:NONE", 0L, "EXTRA:SHOT", 5_000L);

    /** The local times of the carts that were priced, by store. */
    public static final Map<String, LocalDateTime> PRICED_AT = new ConcurrentHashMap<>();

    @Override
    public Optional<PriceBook> version(String version) {
        return List.of("fake-1", "fake-2", "fake-rules").contains(version) ? Optional.of(new Book(version)) : Optional.empty();
    }

    private record Book(String version) implements PriceBook {

        @Override
        public Priced price(Cart cart) {
            requireKnownRules();
            PRICED_AT.put(cart.store(), cart.at());
            List<Priced.Line> lines = new ArrayList<>();
            for (Cart.Line line : cart.lines()) {
                long unit = known(ITEMS, line.item());
                for (String option : line.options()) unit += known(OPTIONS, option);
                boolean promotion = version.equals("fake-2") && line.item().equals("LATTE");
                long discount = promotion ? unit * line.qty() / 10 : 0;
                long net = unit * line.qty() - discount;
                lines.add(new Priced.Line(line.row(), unit, discount, net, promotion ? "PROMO-1" : null, new BigDecimal(8), (net * 16 + 108) / 216));   // half up
            }
            return new Priced(lines.stream().mapToLong(Priced.Line::net).sum(), lines.stream().mapToLong(Priced.Line::discount).sum(),
                    lines.stream().mapToLong(Priced.Line::tax).sum(), lines);
        }

        @Override
        public Consumption.Line consumption(Cart.Line line) {
            requireKnownRules();
            known(ITEMS, line.item());
            String size = null;
            List<Change> changes = new ArrayList<>();
            for (String option : line.options()) {
                known(OPTIONS, option);
                if (option.startsWith("SIZE:")) size = option.substring(5);
                if (option.equals("SUGAR:NONE")) changes.add(Change.toShare("SUGAR", BigDecimal.ZERO));
                if (option.equals("EXTRA:SHOT")) changes.add(Change.by("COFFEE", new BigDecimal(9), "G"));
            }
            return new Consumption.Line(line.row(), line.item(), size, BigDecimal.valueOf(line.qty()), changes);
        }

        private void requireKnownRules() {
            if (version.equals("fake-rules")) throw new PriceBookException(Message.of("pos.price-book.rules-unknown", "version", version, "rules", 9));
        }

        private static long known(Map<String, Long> prices, String code) {
            Long price = prices.get(code);
            if (price == null) throw new PriceBookException(Message.text(code));
            return price;
        }
    }
}
