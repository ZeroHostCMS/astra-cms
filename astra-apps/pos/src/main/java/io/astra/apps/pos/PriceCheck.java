package io.astra.apps.pos;

import io.astra.spi.doc.Document;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Currency;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Prices a sale again with the book its device used, and writes down what differs. It never refuses anything. */
@ApplicationScoped
class PriceCheck {

    /** Why a book refuses every cart: it was made for price rules that this server does not have. */
    private static final String RULES_UNKNOWN = "pos.price-book.rules-unknown";

    /** Every source of price books. */
    @Inject @Any Instance<PriceBooks> sources;
    @Inject BusinessClock clock;
    @Inject TenantProfile tenant;

    Optional<PriceBook> book(String version) {
        if (Pos.blank(version)) return Optional.empty();
        return sources.stream().map(s -> s.version(version)).flatMap(Optional::stream).findFirst();
    }

    void check(Document sale, Optional<PriceBook> book) {
        sale.set("book_total", null);
        if (book.isEmpty()) {
            sale.set("price_check", "UnknownBook");
            return;
        }
        LocalDateTime at = OffsetDateTime.parse(sale.getString("device_time")).atZoneSameInstant(clock.zone()).toLocalDateTime();
        List<Document.Row> lines = sale.rows("lines");
        Priced priced;
        try {
            priced = book.get().price(new Cart(sale.getString("store"), at, lines.stream().map(SaleForm::cartLine).toList()));
        } catch (PriceBookException refused) {
            // The cashier can do nothing about the rules, so this must not look like a cart that was put together wrongly.
            sale.set("price_check", RULES_UNKNOWN.equals(refused.reason().code()) ? "UnknownRules" : "NotPriceable");
            return;
        }
        Currency currency = tenant.baseCurrency();   // asked once: inside a transaction every answer may be a query
        sale.set("book_total", amount(priced.total(), currency));
        boolean same = equal(sale.get("total"), amount(priced.total(), currency)) && lines.size() == priced.lines().size();
        for (int i = 0; same && i < lines.size(); i++) same = same(lines.get(i), priced.lines().get(i), currency);
        sale.set("price_check", same ? "OK" : "Mismatch");
    }

    /** Line by line, because a total can be right by accident while the VAT or a promotion is not. */
    private static boolean same(Document.Row line, Priced.Line priced, Currency currency) {
        return equal(line.get("unit_price"), amount(priced.unitPrice(), currency)) && equal(line.get("discount"), amount(priced.discount(), currency))
                && equal(line.get("net"), amount(priced.net(), currency)) && equal(line.get("tax"), amount(priced.tax(), currency))
                && equal(line.get("tax_rate"), priced.taxRate())
                && Objects.equals(Pos.blank(line.get("promotion")) ? null : line.getString("promotion"), priced.promotion());
    }

    private static BigDecimal amount(long minorUnits, Currency currency) { return Money.ofMinor(minorUnits, currency).amount(); }

    private static boolean equal(Object given, BigDecimal expected) {
        BigDecimal number = Pos.number(given);
        return number == null || expected == null ? number == expected : number.compareTo(expected) == 0;
    }
}
