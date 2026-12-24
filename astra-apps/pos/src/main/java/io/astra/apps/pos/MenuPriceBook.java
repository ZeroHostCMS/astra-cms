package io.astra.apps.pos;

import io.astra.apps.pos.Promotion.Goods;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.i18n.Message;
import io.astra.spi.stock.Consumption;
import io.astra.spi.stock.Consumption.Change;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Prices a cart from the content of a price book. A till does the same in JavaScript, and both must agree to the last
 * dong: {@code META-INF/astra/pos/pos-pricing-cases.json} holds the cases that they share. The rules:
 *
 * <ol>
 *   <li>One piece costs the price of its item and of its options, and never less than nothing.
 *   <li>Promotions with a higher priority choose their lines first. A line has one promotion at most, and all its pieces
 *       count as taken, also when a set needed only some of them.
 *   <li>Among promotions of one priority, the best one that works line by line is noted for each line. Then, one after the
 *       other, the promotion spanning several lines that saves the customer most <em>beyond</em> what is noted for the
 *       lines it needs takes those lines, as long as there is one that saves more. The lines that are left get what is
 *       noted for them. When two save the same, the one listed first in the book wins. This does not try every
 *       combination: a promotion takes the dearest lines it covers, even if another choice would save a little more.
 *   <li>VAT is worked out for each line on what is paid for it; the receipt adds the lines up.
 * </ol>
 */
final class MenuPriceBook implements PriceBook {

    /** Between the code of a modifier group and that of its option. */
    static final String SEPARATOR = ":";

    private record Item(String group, long price, String tax) { }

    private record Modifier(String code, long min, long max, Set<String> items, Set<String> groups, Map<String, Long> options) {

        boolean fits(String item, String group) { return items.contains(item) || groups.contains(group); }
    }

    private final String version;
    private final DocumentService docs;
    private final Map<String, BigDecimal> rates = new HashMap<>();
    private final Map<String, Item> items = new HashMap<>();
    private final List<Modifier> modifiers = new ArrayList<>();
    private final List<Promotion> promotions;

    MenuPriceBook(String version, Map<?, ?> content, DocumentService docs) {
        this.version = version;
        this.docs = docs;
        Fields book = new Fields(content);
        if ("Deduction".equals(book.text("tax_method"))) {   // with Direct the company pays tax on revenue: prices contain no VAT
            for (Fields t : book.list("taxes")) if (t.text("rate") != null) rates.put(t.text("code"), new BigDecimal(t.text("rate")));
        }
        for (Fields i : book.list("items")) items.put(i.text("code"), new Item(i.text("group"), i.whole("price"), i.text("tax")));
        for (Fields m : book.list("modifiers")) {
            Map<String, Long> options = new HashMap<>();
            for (Fields o : m.list("options")) options.put(o.text("code"), o.whole("price"));
            modifiers.add(new Modifier(m.text("code"), m.whole("min"), m.whole("max"), Set.copyOf(m.texts("items")), Set.copyOf(m.texts("groups")), options));
        }
        promotions = Arrays.stream(book.list("promotions")).map(Promotion::of).toList();
    }

    @Override
    public String version() { return version; }

    @Override
    public Priced price(Cart cart) {
        if (cart.lines().isEmpty()) throw refused("pos.cart.empty");
        List<Goods> goods = goods(cart);
        String[] names = new String[goods.size()];
        long[] discounts = new long[goods.size()];
        promote(cart, goods, names, discounts);
        List<Priced.Line> lines = new ArrayList<>();
        long total = 0;
        long discount = 0;
        long tax = 0;
        for (int i = 0; i < goods.size(); i++) {
            Goods g = goods.get(i);
            long net = g.gross() - discounts[i];
            BigDecimal rate = rates.get(items.get(g.item()).tax());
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
            long all = 0;
            for (Cart.Line line : cart.lines()) {
                Item item = check(line);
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
        if (line.qty() < 1) throw refused("pos.cart.quantity-invalid", "item", line.item(), "value", line.qty());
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
        while (true) {
            Promotion best = null;
            long[] shares = null;
            long most = 0;
            for (Promotion p : level) {
                if (p.perLine()) continue;
                long[] candidate = p.discounts(goods, free);
                long gain = 0;
                for (int i = 0; i < candidate.length; i++) if (candidate[i] != Promotion.NOT_TAKEN) gain += candidate[i] - own[i];
                if (gain <= most) continue;
                best = p;
                shares = candidate;
                most = gain;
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
