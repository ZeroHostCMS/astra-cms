package io.astra.apps.pos;

import io.astra.apps.pos.Promotion.Goods;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.i18n.Message;
import io.astra.spi.stock.Consumption;
import io.astra.spi.stock.Consumption.Change;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * Prices a cart from the content of a price book. The till does the same in {@code pricing.js}, and both must agree to the
 * last dong: {@code META-INF/astra/pos/pos-pricing-cases.json} holds the cases that they share. {@link PriceBookContent}
 * writes the book; a list or a value that a rule calls missing may also be empty. The rules:
 *
 * <ol>
 *   <li><b>Numbers.</b> Amounts are whole numbers. Products of amounts can be larger than JavaScript keeps exactly, so they
 *       need whole numbers of any size; a percentage is a decimal text and is used exactly. <em>Half up</em> means to the
 *       nearest whole number, and a half to the next larger one.
 *   <li><b>Refusals</b>, the first that applies, each with its code after {@code pos.cart.} unless given in full:
 *       {@code rules} in the book is missing or not {@link #RULES} ({@code pos.price-book.rules-unknown}); the cart has no lines
 *       ({@code empty}); it has more than {@link #MAX_LINES} ({@code lines-too-many}). Then for each line, in the order of the
 *       cart: its quantity is not a whole number from 1 to {@link #MAX_QUANTITY} ({@code quantity-invalid}); its item is not in
 *       the book ({@code item-unknown}); for each of its options in turn, no modifier group that names the item or its item
 *       group has the option ({@code option-unknown}), or the same option came earlier in the line ({@code option-repeated});
 *       for each of those modifier groups in the order of the book, fewer options than {@code min} are chosen
 *       ({@code options-too-few}) or more than {@code max} ({@code options-too-many}); more than one chosen option is {@code sized}
 *       ({@code two-sizes}). Last, when nothing is wrong with any line, the sum over all lines of the quantity times the larger
 *       of the item's price and the price of a piece is above 9007199254740991 ({@code amount-too-large}). A modifier group
 *       that names nothing is for no item.
 *   <li><b>Price of a piece:</b> the price of its item and of its options, and never less than nothing. The gross amount of a
 *       line is that times its quantity.
 *   <li><b>Order of the lines.</b> For all that follows, lines are put in the order of their item code, then the price of a
 *       piece, then the quantity, each the smallest first, and never in the order of the cart: ringing up the same things
 *       in another order gives the same total and the same VAT. Codes compare by code unit, as {@code <} does for texts in
 *       JavaScript, and not by the rules of a language or ignoring case: {@code SYRUP} comes before {@code Soda}. Lines
 *       that are equal in all three keep the order of the cart.
 *   <li><b>Which promotions run.</b> The store of the cart is among {@code stores}, or there are none. With {@code from} and
 *       {@code until}, the minute of the cart is at {@code from} or later and before {@code until}; when {@code until} is not later than
 *       {@code from}, the hours pass midnight, and it is at {@code from} or later or before {@code until}. A book has both, written
 *       {@code HH:mm}, or neither. The day that counts is that of the cart, or the day before when the hours pass midnight and
 *       the minute is before {@code from}. That day is not before {@code first} and not after {@code last}, where these are given, and
 *       its weekday (1 is Monday, 7 is Sunday) is among {@code days}, or there are none.
 *   <li><b>What a promotion covers.</b> Lines whose item is among {@code items} or whose item group is among {@code groups}; all
 *       lines when it names neither. A combo has parts in {@code combo} instead: each names one {@code item} or one item group,
 *       {@code group}, and a number of pieces, {@code qty}.
 *   <li><b>Discount line by line.</b> {@code PercentOff}: that percentage of the gross amount, rounded half up once for the line.
 *       {@code AmountOff}: {@code amount} for each piece, and never more than the price of a piece.
 *   <li><b>Priorities.</b> Promotions with a higher priority choose their lines first. A line has one promotion at most, and all
 *       its pieces count as taken, also when a set needed only some of them.
 *   <li><b>Within one priority</b>, the largest discount line by line is noted for each free line as its own discount, with its
 *       promotion; when two are the same, the one listed first in the book. A discount of zero counts as none: nothing is
 *       noted, and the line stays free for lower priorities. Then, for each promotion that spans lines in the order of the
 *       book, there are two tries, one directly after the other: on all free lines, and on the free lines whose own
 *       discount is zero. A try uses the lines that have at least one piece in one of its full sets, paid or free. It gains
 *       what it takes off, less the own discounts of the lines it uses. The try with the largest gain above zero takes all
 *       lines it uses, also one whose share of the discount is zero; of two with the same gain it is the one tried first. This
 *       is repeated with the lines still free until no try gains anything. The lines that are left get their own discount.
 *   <li><b>Row of pieces.</b> A promotion that spans lines puts pieces in a row, the dearest first. At equal prices the line with
 *       the smaller own discount, counted for the whole line, goes first, and then the order of the lines above decides.
 *   <li><b>{@code BuyGet}.</b> The row holds the covered pieces by their price <em>with</em> options. It is cut from the start
 *       into sets of {@code buy + get} pieces, and the last {@code get} of each set are free. Pieces after the last full set
 *       have no part in it.
 *   <li><b>{@code Combo}.</b> The row holds the pieces by the price of their item <em>without</em> options. One set takes, for each
 *       part in the order of the book, the first {@code qty} pieces in the row that fit the part and are not in the set yet. It
 *       saves the sum of their prices without options, less {@code amount}, the price of the combo. Sets are made one after the other out of the pieces that are left,
 *       until one cannot be filled or saves nothing.
 *   <li><b>Splitting.</b> What a try takes off is what all its sets save together, and at most what all pieces in them cost
 *       with options, the paid ones too. It is split over their lines by that cost, in the order of the lines above, not that of the row:
 *       the lines up to and including one get the discount times their cost, divided by the cost of all and rounded down,
 *       and the line gets that less what the lines before it got.
 *   <li><b>Tax rate.</b> The tax of an item has a {@code rate}, and may have {@code later} ones, listed by their first day
 *       {@code from} with the earliest first. The rate of a line is that of the last one whose {@code from} is not after the
 *       calendar day of the cart, and {@code rate} when there is none. The calendar day is the one in the time of the cart, also
 *       when a promotion that passes midnight counts as the day before.
 *   <li><b>VAT.</b> For each line, on its gross amount less its discount: that times its rate, divided by 100 plus the rate, rounded
 *       half up. When {@code tax_method} is not {@code Deduction} or the tax of the item has no {@code rate}, the line has no rate
 *       and its VAT is zero; a rate of 0 is a rate and is shown. The receipt adds the lines up.
 * </ol>
 *
 * <p><b>Not always the best price.</b> Not every way to share lines among promotions of one priority is tried. In 20,000
 * random carts of two to six lines, with promotions made to overlap, a better price existed for 1.9 % of the carts with two
 * promotions of one priority, 4.5 % with three and 6.8 % with four; the customer then paid about 9,000 dong too much on
 * average and 60,000 at most. In rare carts one more item can still raise the total by more than its price. Promotions of different
 * priorities do not compete, so a shop that wants to decide itself gives them different ones. And because a line has one
 * promotion, three lattes on one line may cost more than on three lines when a combo needs one of them.
 *
 * <p><b>Changing a rule.</b> Tills price with the rules they were built with, so a change that can alter any amount needs
 * the next number in {@link #RULES}. Sales made under the old number may still arrive then: price them with the old rules.
 */
final class MenuPriceBook implements PriceBook {

    /** Between the code of a modifier group and that of its option. */
    static final String SEPARATOR = ":";

    /** Which rules a book is meant for; it is part of the book. A till refuses a book with a number it does not know, and so does this class. */
    static final int RULES = 1;

    /** What one receipt may hold. A till refuses more, so that every sale it makes is one the server can price. */
    static final int MAX_LINES = 200;
    static final int MAX_QUANTITY = 10_000;

    /** @param later the rates that take over from {@code rate}, by their first day */
    private record Tax(BigDecimal rate, NavigableMap<LocalDate, BigDecimal> later) {

        BigDecimal on(LocalDate day) {
            Map.Entry<LocalDate, BigDecimal> last = later.floorEntry(day);
            return last == null ? rate : last.getValue();
        }
    }

    private record Item(String group, long price, String tax) { }

    private record Modifier(String code, long min, long max, Set<String> items, Set<String> groups, Map<String, Long> options, Set<String> sized) {

        boolean fits(String item, String group) { return items.contains(item) || groups.contains(group); }
    }

    private final String version;
    private final DocumentService docs;
    private final long rules;
    private final Map<String, Tax> taxes = new HashMap<>();
    private final Map<String, Item> items = new HashMap<>();
    private final List<Modifier> modifiers = new ArrayList<>();
    private final List<Promotion> promotions;

    MenuPriceBook(String version, Map<?, ?> content, DocumentService docs) {
        this.version = version;
        this.docs = docs;
        Fields given = new Fields(content);
        rules = given.whole("rules");
        Fields book = rules == RULES ? given : new Fields(Map.of());   // other rules may come with content of another form
        if ("Deduction".equals(book.text("tax_method"))) {   // with Direct the company pays tax on revenue: prices contain no VAT
            for (Fields t : book.list("taxes")) {
                if (t.text("rate") == null) continue;
                NavigableMap<LocalDate, BigDecimal> later = new TreeMap<>();
                for (Fields l : t.list("later")) later.put(LocalDate.parse(l.text("from")), new BigDecimal(l.text("rate")));
                taxes.put(t.text("code"), new Tax(new BigDecimal(t.text("rate")), later));
            }
        }
        for (Fields i : book.list("items")) items.put(i.text("code"), new Item(i.text("group"), i.whole("price"), i.text("tax")));
        for (Fields m : book.list("modifiers")) {
            Map<String, Long> options = new HashMap<>();
            Set<String> sized = new HashSet<>();
            for (Fields o : m.list("options")) {
                options.put(o.text("code"), o.whole("price"));
                if ("true".equals(o.text("sized"))) sized.add(o.text("code"));
            }
            modifiers.add(new Modifier(m.text("code"), m.whole("min"), m.whole("max"), Set.copyOf(m.texts("items")), Set.copyOf(m.texts("groups")), options, sized));
        }
        promotions = Arrays.stream(book.list("promotions")).map(Promotion::of).toList();
    }

    @Override
    public String version() { return version; }

    @Override
    public Priced price(Cart cart) {
        requireKnownRules();
        if (cart.lines().isEmpty()) throw refused("pos.cart.empty");
        if (cart.lines().size() > MAX_LINES) throw refused("pos.cart.lines-too-many", "max", MAX_LINES);
        List<Goods> goods = goods(cart);
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < goods.size(); i++) order.add(i);
        order.sort(Comparator.comparing((Integer i) -> goods.get(i).item()).thenComparing(i -> goods.get(i).unit()).thenComparing(i -> goods.get(i).qty()));
        String[] sortedNames = new String[goods.size()];
        long[] sortedDiscounts = new long[goods.size()];
        promote(cart, order.stream().map(goods::get).toList(), sortedNames, sortedDiscounts);
        String[] names = new String[goods.size()];
        long[] discounts = new long[goods.size()];
        for (int i = 0; i < goods.size(); i++) {
            names[order.get(i)] = sortedNames[i];
            discounts[order.get(i)] = sortedDiscounts[i];
        }
        List<Priced.Line> lines = new ArrayList<>();
        long total = 0;
        long discount = 0;
        long tax = 0;
        for (int i = 0; i < goods.size(); i++) {
            Goods g = goods.get(i);
            long net = g.gross() - discounts[i];
            Tax of = taxes.get(items.get(g.item()).tax());
            BigDecimal rate = of == null ? null : of.on(cart.at().toLocalDate());
            long vat = rate == null ? 0 : Amounts.vatInside(net, rate);
            lines.add(new Priced.Line(cart.lines().get(i).row(), g.unit(), discounts[i], net, names[i], rate, vat));
            total += net;
            discount += discounts[i];
            tax += vat;
        }
        return new Priced(total, discount, tax, lines);
    }

    @Override
    public Consumption.Line consumption(Cart.Line line) {
        requireKnownRules();
        check(line);
        Map<String, Document> groups = new LinkedHashMap<>();
        String size = null;
        List<Change> changes = new ArrayList<>();
        for (String option : line.options()) {
            String[] codes = option.split(SEPARATOR, 2);
            Document group = groups.computeIfAbsent(codes[0], code -> docs.get("ModifierGroup", code).orElse(null));
            if (group == null) continue;
            for (Document.Row row : group.rows("options")) {
                if (size == null && codes[1].equals(row.getString("code")) && !blank(row.getString("size"))) size = row.getString("size");
            }
            for (Document.Row row : group.rows("effects")) {
                if (codes[1].equals(row.getString("option"))) changes.add(change(row));
            }
        }
        return new Consumption.Line(line.row(), line.item(), size, BigDecimal.valueOf(line.qty()), changes);
    }

    private void requireKnownRules() {
        if (rules != RULES) throw refused("pos.price-book.rules-unknown", "version", version, "rules", rules);
    }

    private static Change change(Document.Row effect) {
        return blank(effect.getString("share"))
                ? Change.by(effect.getString("item"), new BigDecimal(effect.getString("quantity")), effect.getString("unit"))
                : Change.toShare(effect.getString("item"), new BigDecimal(effect.getString("share")));
    }

    private static boolean blank(String text) { return text == null || text.isBlank(); }

    /** The lines with their prices; refuses amounts that a till could not add up exactly. */
    private List<Goods> goods(Cart cart) {
        List<Goods> out = new ArrayList<>();
        try {
            List<Item> checked = cart.lines().stream().map(this::check).toList();   // what is wrong with a line is told before the sum
            long all = 0;
            for (int i = 0; i < checked.size(); i++) {
                Item item = checked.get(i);
                Cart.Line line = cart.lines().get(i);
                long unit = item.price();
                for (String option : line.options()) unit = Math.addExact(unit, optionPrice(option));
                unit = Math.max(0, unit);
                all = Math.addExact(all, Math.multiplyExact(Math.max(item.price(), unit), line.qty()));   // a combo counts without options
                out.add(new Goods(line.item(), item.group(), item.price(), unit, line.qty()));
            }
            if (all <= Amounts.MAX) return out;
        } catch (ArithmeticException tooLargeForLong) {
            // refused below like any other amount that is too large
        }
        throw refused("pos.cart.amount-too-large", "max", Amounts.MAX);
    }

    private long optionPrice(String option) {
        return modifiers.stream().map(m -> m.options().get(option)).filter(p -> p != null).findFirst().orElseThrow();
    }

    private Item check(Cart.Line line) {
        if (line.qty() < 1 || line.qty() > MAX_QUANTITY) throw refused("pos.cart.quantity-invalid", "item", line.item(), "value", line.qty(), "max", MAX_QUANTITY);
        Item item = items.get(line.item());
        if (item == null) throw refused("pos.cart.item-unknown", "item", line.item());
        List<Modifier> offered = modifiers.stream().filter(m -> m.fits(line.item(), item.group())).toList();
        Set<String> seen = new HashSet<>();
        for (String option : line.options()) {
            if (offered.stream().noneMatch(m -> m.options().containsKey(option))) throw refused("pos.cart.option-unknown", "item", line.item(), "option", option);
            if (!seen.add(option)) throw refused("pos.cart.option-repeated", "item", line.item(), "option", option);
        }
        for (Modifier m : offered) {
            long chosen = line.options().stream().filter(m.options()::containsKey).count();
            if (chosen < m.min()) throw refused("pos.cart.options-too-few", "item", line.item(), "group", m.code(), "min", m.min());
            if (chosen > m.max()) throw refused("pos.cart.options-too-many", "item", line.item(), "group", m.code(), "max", m.max());
        }
        if (line.options().stream().filter(option -> offered.stream().anyMatch(m -> m.sized().contains(option))).count() > 1) {
            throw refused("pos.cart.two-sizes", "item", line.item());
        }
        return item;
    }

    /** Fills in the promotion and the discount of each line. The book lists promotions by priority, the highest first. */
    private void promote(Cart cart, List<Goods> goods, String[] names, long[] discounts) {
        boolean[] free = new boolean[goods.size()];
        Arrays.fill(free, true);
        List<Promotion> running = promotions.stream().filter(p -> p.runs(cart.store(), cart.at())).toList();
        for (int from = 0, to; from < running.size(); from = to) {
            to = from;
            while (to < running.size() && running.get(to).priority() == running.get(from).priority()) to++;
            promote(running.subList(from, to), goods, free, names, discounts);
        }
    }

    /** One priority. */
    private static void promote(List<Promotion> level, List<Goods> goods, boolean[] free, String[] names, long[] discounts) {
        String[] noted = new String[free.length];
        long[] own = new long[free.length];
        for (Promotion p : level) {
            if (!p.perLine()) continue;
            for (int i = 0; i < free.length; i++) {
                long discount = free[i] ? p.discount(goods.get(i)) : 0;
                if (discount <= own[i]) continue;
                own[i] = discount;
                noted[i] = p.name();
            }
        }
        boolean[] plain = new boolean[free.length];
        while (true) {
            boolean anyNoted = false;
            for (int i = 0; i < free.length; i++) {
                plain[i] = free[i] && own[i] == 0;
                anyNoted |= free[i] && own[i] > 0;
            }
            Promotion best = null;
            long[] shares = null;
            long most = 0;
            for (Promotion p : level) {
                if (p.perLine()) continue;
                for (boolean[] lines : anyNoted ? List.of(free, plain) : List.of(free)) {
                    long[] candidate = p.discounts(goods, lines, own);
                    long gain = 0;
                    for (int i = 0; i < candidate.length; i++) if (candidate[i] != Promotion.NOT_TAKEN) gain += candidate[i] - own[i];
                    if (gain <= most) continue;
                    best = p;
                    shares = candidate;
                    most = gain;
                }
            }
            if (best == null) break;
            for (int i = 0; i < shares.length; i++) if (shares[i] != Promotion.NOT_TAKEN) take(i, best.name(), shares[i], free, names, discounts);
        }
        for (int i = 0; i < free.length; i++) if (free[i] && noted[i] != null) take(i, noted[i], own[i], free, names, discounts);
    }

    private static void take(int line, String promotion, long discount, boolean[] free, String[] names, long[] discounts) {
        free[line] = false;
        names[line] = promotion;
        discounts[line] = discount;
    }

    private static PriceBookException refused(String code, Object... namesAndValues) {
        return new PriceBookException(Message.of(code, namesAndValues));
    }
}
