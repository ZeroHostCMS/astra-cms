package io.astra.apps.pos;

import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import io.astra.spi.money.Money;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Currency;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;

/**
 * What past sales would have come to with one more promotion. Every sale is priced twice with {@link MenuPriceBook}, the
 * calculator the server checks tills with, and with the content of the book it was made with: once as it is, once with the
 * offer added where a price book would have it. So the difference is the offer's and nothing else's. It writes nothing.
 *
 * <p>Sales are read shift by shift, the newest first, and only their fields that matter; what is kept is sums and a few
 * samples. The memory it takes is therefore that of the largest shift, however many days are asked for.
 */
@ApplicationScoped
class PromotionBacktest {

    static final int MOST_DAYS = 90;
    static final int USUAL_DAYS = 30;
    /** Sales and returns read for one backtest; returns are not priced. */
    static final int MOST_SALES = 10_000;

    /** Names the offer that the figures belong to, by all that a till would calculate with. */
    static final String DIGEST = "offer_digest";

    static final String ASSUMPTION = "The same purchases priced again with the offer added, as if it had run all these days. It assumes that customers would have bought "
            + "exactly the same things. It is no forecast: it cannot tell whether more people would come, or buy more to get the offer.";

    private static final int MOST_SHIFTS_A_DAY = 5_000;
    private static final int SAMPLES = 5;
    /** Books that stay parsed. Sales come in the order of time and so do books, so a few are enough. */
    private static final int BOOKS_KEPT = 16;
    /** What an offer without a document is called; it sorts behind the name of every promotion, as the next one made would. */
    private static final String UNSAVED = "~draft";
    /** The days an offer is planned for lie ahead, and none of the sales does. */
    private static final Set<String> DATES = Set.of("first", "last");

    @Inject DocumentService docs;
    @Inject BusinessClock clock;
    @Inject TenantProfile tenant;

    /** A price book without the offer and with it; or why sales made with it cannot be priced. */
    private record Books(MenuPriceBook before, MenuPriceBook after) { }

    private record Sample(String sale, String number, BigDecimal before, BigDecimal after) {

        BigDecimal saved() { return before.subtract(after); }
    }

    /** Sums over all sales priced so far, with amounts in the currency's own unit. */
    private static final class Tally {

        private int sales;
        private int read;
        private BigDecimal revenueBefore = BigDecimal.ZERO;
        private BigDecimal revenueAfter = BigDecimal.ZERO;
        private BigDecimal discountBefore = BigDecimal.ZERO;
        private BigDecimal discountAfter = BigDecimal.ZERO;
        private BigDecimal taxBefore = BigDecimal.ZERO;
        private BigDecimal taxAfter = BigDecimal.ZERO;
        private BigDecimal cost = BigDecimal.ZERO;
        private final Evidence affected = new Evidence();
        private final Evidence costIncomplete = new Evidence();
        private final Evidence soldAtAnotherPrice = new Evidence();
        private final Map<String, Evidence> notPriced = new TreeMap<>();
        private final PriorityQueue<Sample> samples = new PriorityQueue<>(Comparator.comparing(Sample::saved));
        private LocalDate reached;
        private boolean cutShort;
    }

    static int days(Object argument) {
        if (argument == null) return USUAL_DAYS;
        BigDecimal days = argument instanceof Integer n ? BigDecimal.valueOf(n) : null;
        if (days == null || days.signum() <= 0 || days.compareTo(BigDecimal.valueOf(MOST_DAYS)) > 0) {
            throw new InvalidArgumentException(Message.of("pos.agent.days-invalid", "field", "days", "max", MOST_DAYS));
        }
        return days.intValueExact();
    }

    /** All that a till would calculate with, also the days: they change no figure here, but whoever approves has seen the offer with them. */
    static String digest(Document promotion) {
        Map<String, Object> offer = PriceBookContent.promotion(promotion);
        offer.keySet().removeAll(Set.of("name", "title"));
        offer.values().removeIf(Objects::isNull);   // an offer that is only described may have no first day yet
        return PosPriceBookHook.digest(offer);
    }

    private static Map<String, Object> offer(Document promotion) {
        Map<String, Object> offer = PriceBookContent.promotion(promotion);
        offer.keySet().removeAll(DATES);
        offer.remove("title");
        offer.put("name", promotion.name() == null ? UNSAVED : promotion.name());
        return offer;
    }

    /**
     * @param withCosts whether to tell the margins themselves. Their difference is that of the revenue less that of the VAT and
     *                  contains no cost; one margin does, and over few sales it is the cost of an item.
     */
    Map<String, Object> run(Document promotion, int days, boolean withCosts) {
        Map<String, Object> offer = offer(promotion);
        List<String> stores = MenuTargets.named(promotion, "stores", "store");
        Currency currency = tenant.baseCurrency();
        LocalDate to = clock.today();
        LocalDate from = to.minusDays(days - 1L);
        Map<String, Optional<Books>> books = new LinkedHashMap<>(BOOKS_KEPT, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Optional<Books>> eldest) { return size() > BOOKS_KEPT; }
        };
        Tally tally = new Tally();
        for (LocalDate day = to; !day.isBefore(from) && !tally.cutShort; day = day.minusDays(1)) {
            List<Document> shifts = docs.findTogether(List.of(new Selection(Pos.SHIFT, Map.of("business_date", day.toString()), List.of("store"), MOST_SHIFTS_A_DAY + 1))).getFirst();
            tally.reached = day;
            if (shifts.size() > MOST_SHIFTS_A_DAY) {
                shifts = shifts.subList(0, MOST_SHIFTS_A_DAY);
                tally.cutShort = true;
            }
            for (Document shift : shifts) {
                if (!stores.isEmpty() && !stores.contains(shift.getString("store"))) continue;
                if (!addShift(shift.name(), offer, books, currency, tally)) break;
            }
        }
        return answer(tally, digest(promotion), stores, from, to, currency, withCosts);
    }

    /** False once there are more sales than one backtest prices. */
    private boolean addShift(String shift, Map<String, Object> offer, Map<String, Optional<Books>> books, Currency currency, Tally tally) {
        int left = MOST_SALES - tally.read;
        // By nothing but the shift: with the kind as a second condition PostgreSQL may use that index instead, and read every sale
        // the tenant ever made for each shift. Returns are few and sorted out below.
        // At one moment, so that no sale is without its cost; one sale more than there is room for tells that some are left out.
        List<List<Document>> found = docs.findTogether(List.of(
                new Selection(Pos.SALE, Map.of("shift", shift, "docstatus", "1"),
                        List.of("kind", "receipt_number", "store", "device_time", "price_book", "lines", "total"), left + 1),
                new Selection(Pos.COST, Map.of("shift", shift), List.of("sale", "stock_check", "value"), Pos.MOST_RECEIPTS + 1)));
        Map<String, Document> costs = new HashMap<>();
        for (Document cost : found.get(1)) costs.put(cost.getString("sale"), cost);
        List<Document> sales = found.get(0);
        if (sales.size() > left) {
            sales = sales.subList(0, left);
            tally.cutShort = true;
        }
        for (Document sale : sales) {
            tally.read++;
            if (!PosSaleHook.isReturn(sale)) add(sale, costs.get(sale.name()), offer, books, currency, tally);
        }
        return !tally.cutShort;
    }

    private void add(Document sale, Document cost, Map<String, Object> offer, Map<String, Optional<Books>> books, Currency currency, Tally tally) {
        String version = Pos.blank(sale.get("price_book")) ? "" : sale.getString("price_book");
        Optional<Books> book = books.get(version);
        if (book == null) {
            book = version.isEmpty() ? Optional.empty() : docs.get(PosPriceBookHook.DOCTYPE, version).map(d -> books(d, offer));
            books.put(version, book);
        }
        if (book.isEmpty()) {
            tally.notPriced.computeIfAbsent("UnknownBook", r -> new Evidence()).add(sale.name());
            return;
        }
        LocalDateTime at = OffsetDateTime.parse(sale.getString("device_time")).atZoneSameInstant(clock.zone()).toLocalDateTime();
        Priced before;
        Priced after;
        try {
            Cart cart = new Cart(sale.getString("store"), at, sale.rows("lines").stream().map(SaleForm::cartLine).toList());
            before = book.get().before().price(cart);
            after = book.get().after().price(cart);
        } catch (PriceBookException refused) {
            String reason = refused.reason().code().equals("pos.price-book.rules-unknown") ? "UnknownRules" : "NotPriceable";
            tally.notPriced.computeIfAbsent(reason, r -> new Evidence()).add(sale.name());
            return;
        }
        BigDecimal was = amount(before.total(), currency);
        BigDecimal would = amount(after.total(), currency);
        tally.sales++;
        tally.revenueBefore = tally.revenueBefore.add(was);
        tally.revenueAfter = tally.revenueAfter.add(would);
        tally.discountBefore = tally.discountBefore.add(amount(before.discount(), currency));
        tally.discountAfter = tally.discountAfter.add(amount(after.discount(), currency));
        tally.taxBefore = tally.taxBefore.add(amount(before.tax(), currency));
        tally.taxAfter = tally.taxAfter.add(amount(after.tax(), currency));
        if (cost != null && !Pos.blank(cost.get("value"))) tally.cost = tally.cost.subtract(Pos.number(cost.get("value")));   // the stock lost it
        if (cost == null || !"Complete".equals(cost.getString("stock_check"))) tally.costIncomplete.add(sale.name());
        if (Pos.number(sale.get("total")).compareTo(was) != 0) tally.soldAtAnotherPrice.add(sale.name());
        if (after.lines().stream().anyMatch(line -> offer.get("name").equals(line.promotion()))) {
            tally.affected.add(sale.name());
            tally.samples.add(new Sample(sale.name(), sale.getString("receipt_number"), was, would));
            if (tally.samples.size() > SAMPLES) tally.samples.poll();
        }
    }

    /** The offer goes where {@link PriceBookContent} would put it: by priority, the highest first, and then by name. */
    private Books books(Document book, Map<String, Object> offer) {
        Map<?, ?> content = (Map<?, ?>) book.get("content");
        List<Object> promotions = new ArrayList<>(content.get("promotions") instanceof List<?> list ? list : List.of());
        Fields added = new Fields(offer);
        int at = 0;
        while (at < promotions.size() && !goesBefore(added, new Fields((Map<?, ?>) promotions.get(at)))) at++;
        promotions.add(at, offer);
        Map<Object, Object> with = new LinkedHashMap<>(content);
        with.put("promotions", promotions);
        return new Books(new MenuPriceBook(book.name(), content, docs), new MenuPriceBook(book.name(), with, docs));
    }

    private static boolean goesBefore(Fields offer, Fields other) {
        int byPriority = Long.compare(offer.whole("priority"), other.whole("priority"));
        return byPriority > 0 || byPriority == 0 && offer.text("name").compareTo(other.text("name")) < 0;
    }

    private static Map<String, Object> answer(Tally t, String digest, List<String> stores, LocalDate from, LocalDate to, Currency currency, boolean withCosts) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assumption", ASSUMPTION);
        out.put("from", from.toString());
        out.put("to", to.toString());
        out.put("stores", stores.isEmpty() ? "all" : stores);
        out.put("currency", currency.getCurrencyCode());
        out.put("sales_repriced", t.sales);
        out.put("receipts_affected", t.affected.counted());
        out.put("revenue_vat_included", compared(t.revenueBefore, t.revenueAfter));
        out.put("discount", compared(t.discountBefore, t.discountAfter));
        BigDecimal marginBefore = t.revenueBefore.subtract(t.taxBefore).subtract(t.cost);
        BigDecimal marginAfter = t.revenueAfter.subtract(t.taxAfter).subtract(t.cost);
        if (withCosts) {
            out.put("margin_without_vat", compared(marginBefore, marginAfter));
        } else {
            out.put("margin_without_vat", Map.of("difference", Evidence.number(marginAfter.subtract(marginBefore))));
            out.put("margin_note", "Only the difference. Somebody who may read costs gets the margins themselves, and sees whether goods are sold below cost, by running pos_promotion_backtest.");
        }
        out.put("samples_with_most_saved", t.samples.stream().sorted(Comparator.comparing(Sample::saved).reversed().thenComparing(Sample::sale)).map(s -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sale", s.sale());
            m.put("receipt_number", s.number());
            m.put("before", Evidence.number(s.before()));
            m.put("with_offer", Evidence.number(s.after()));
            return m;
        }).toList());
        Map<String, Object> notPriced = new LinkedHashMap<>();
        t.notPriced.forEach((reason, sales) -> notPriced.put(reason, sales.counted()));
        out.put("sales_not_repriced", notPriced);
        if (withCosts && t.costIncomplete.count() > 0) {
            out.put("margin_too_high_because_cost_is_incomplete", t.costIncomplete.counted());
        }
        if (t.soldAtAnotherPrice.count() > 0) out.put("sold_at_another_price_than_the_book", t.soldAtAnotherPrice.counted());
        out.put("left_out", "Returns, and sales that were never submitted.");
        out.put("cut_short", t.cutShort);
        if (t.cutShort) {
            out.put("cut_short_note", "Only the newest " + t.read + " receipts were read, back to a part of " + t.reached + ". Ask for fewer days or name stores to cover a period in full.");
        }
        out.put(DIGEST, digest);
        return out;
    }

    private static Map<String, Object> compared(BigDecimal before, BigDecimal after) {
        BigDecimal difference = after.subtract(before);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("before", Evidence.number(before));
        out.put("with_offer", Evidence.number(after));
        out.put("difference", Evidence.number(difference));
        if (before.signum() > 0) out.put("difference_percent", Evidence.number(difference.movePointRight(2).divide(before, 2, RoundingMode.HALF_UP)));
        return out;
    }

    private static BigDecimal amount(long minorUnits, Currency currency) { return Money.ofMinor(minorUnits, currency).amount(); }
}
