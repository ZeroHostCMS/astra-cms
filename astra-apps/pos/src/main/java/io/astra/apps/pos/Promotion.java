package io.astra.apps.pos;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

/**
 * A promotion as a price book holds it. Empty lists and nulls do not limit anything.
 *
 * @param amount what it takes off each piece, or what one combo costs
 * @param from   the first minute of the day it runs, as {@code HH:MM}, and {@code until} the first minute it no longer does.
 *              With {@code until} at or before {@code from} it runs past midnight, and the hours after midnight belong to
 *              the day it started: a Friday offer from 22:00 to 02:00 ends on Saturday at 02:00, also on its last day
 * @param sets   what one combo is made of; pieces are taken for its parts in this order
 */
record Promotion(String name, int priority, Kind kind, BigDecimal percent, long amount, int buy, int get,
                 Set<String> items, Set<String> groups, List<Part> sets, Set<String> stores,
                 LocalDate first, LocalDate last, String from, String until, Set<DayOfWeek> days) {

    /** The names are those of the DocType's options. */
    enum Kind { PercentOff, AmountOff, BuyGet, Combo }

    /** Pieces of one item, or of any items of one group. */
    record Part(String item, String group, int qty) {

        boolean takes(Goods goods) { return item != null ? item.equals(goods.item()) : group.equals(goods.group()); }
    }

    /**
     * A line of a cart with its prices.
     *
     * @param base one piece without its options
     * @param unit one piece with its options
     */
    record Goods(String item, String group, long base, long unit, int qty) {

        long gross() { return unit * qty; }
    }

    /** What a promotion gives: the discount of each line, and {@link #NOT_TAKEN} for a line that has no part in it. */
    static final long NOT_TAKEN = -1;

    static Promotion of(Fields p) {
        Fields[] sets = p.list("combo");
        return new Promotion(p.text("name"), (int) p.whole("priority"), Kind.valueOf(p.text("kind")),
                p.text("percent") == null ? null : new BigDecimal(p.text("percent")), p.whole("amount"), (int) p.whole("buy"), (int) p.whole("get"),
                Set.copyOf(p.texts("items")), Set.copyOf(p.texts("groups")),
                Arrays.stream(sets).map(s -> new Part(s.text("item"), s.text("group"), (int) s.whole("qty"))).toList(), Set.copyOf(p.texts("stores")),
                date(p.text("first")), date(p.text("last")), p.text("from"), p.text("until"),
                p.numbers("days").stream().map(d -> DayOfWeek.of(d.intValue())).collect(Collectors.toSet()));
    }

    private static LocalDate date(String text) { return text == null ? null : LocalDate.parse(text); }

    boolean runs(String store, LocalDateTime at) {
        if (!stores.isEmpty() && !stores.contains(store)) return false;
        LocalDate day = at.toLocalDate();
        if (from != null) {
            String time = "%02d:%02d".formatted(at.getHour(), at.getMinute());
            boolean started = time.compareTo(from) >= 0;
            boolean open = time.compareTo(until) < 0;
            if (from.compareTo(until) < 0) {
                if (!started || !open) return false;
            } else if (!started) {
                if (!open) return false;
                day = day.minusDays(1);
            }
        }
        return (first == null || !day.isBefore(first)) && (last == null || !day.isAfter(last)) && (days.isEmpty() || days.contains(day.getDayOfWeek()));
    }

    /** Whether each line has its discount on its own, so that lines do not depend on one another. */
    boolean perLine() { return kind == Kind.PercentOff || kind == Kind.AmountOff; }

    /** For a promotion that works {@link #perLine}: what it takes off a line. */
    long discount(Goods line) {
        if (!covers(line)) return 0;
        return kind == Kind.PercentOff ? Amounts.percentOf(line.gross(), percent) : Math.min(amount, line.unit()) * line.qty();
    }

    /**
     * For one that spans lines: what it takes off each of the {@code free} lines.
     *
     * @param own what each line would save without it; of two pieces with one price, the one that would save less is used first
     */
    long[] discounts(List<Goods> lines, boolean[] free, long[] own) {
        return kind == Kind.Combo ? combos(lines, free, own) : freePieces(lines, free, own);
    }

    /**
     * All pieces are put in a row, the dearest first, and cut into sets of {@code buy + get}
     * pieces; the last {@code get} of each set are free. Pieces left over at the end have no part in it.
     */
    private long[] freePieces(List<Goods> lines, boolean[] free, long[] own) {
        List<Integer> row = dearestFirst(lines, Goods::unit, own).stream().filter(i -> free[i] && covers(lines.get(i))).toList();
        long pieces = row.stream().mapToLong(i -> lines.get(i).qty()).sum();
        long inSets = pieces - pieces % (buy + get);
        long discount = 0;
        long[] taken = new long[lines.size()];
        long at = 0;
        for (int i : row) {
            long start = Math.min(at, inSets);
            long end = Math.min(at + lines.get(i).qty(), inSets);
            taken[i] = end - start;
            discount += (freeAmong(end) - freeAmong(start)) * lines.get(i).unit();
            at += lines.get(i).qty();
        }
        return shared(discount, lines, taken);
    }

    /** How many of the first {@code pieces} are free. */
    private long freeAmong(long pieces) {
        return pieces / (buy + get) * get + Math.max(0, pieces % (buy + get) - buy);
    }

    /**
     * Sets are made one after the other, each out of the dearest pieces that are left, for as long as a set costs less
     * than its pieces. The combo price stands for the items themselves: what options add or take off stays.
     */
    private long[] combos(List<Goods> lines, boolean[] free, long[] own) {
        List<Integer> row = dearestFirst(lines, Goods::base, own).stream().filter(i -> free[i]).toList();
        long[] left = new long[lines.size()];
        for (int i : row) left[i] = lines.get(i).qty();
        long[] taken = new long[lines.size()];
        long discount = 0;
        while (true) {
            long[] set = oneSet(lines, row, left);
            if (set == null) break;
            long saving = -amount;
            long times = Long.MAX_VALUE;   // the next sets are the same until one of these lines runs short
            for (int i : row) {
                if (set[i] == 0) continue;
                saving += set[i] * lines.get(i).base();
                times = Math.min(times, left[i] / set[i]);
            }
            if (saving <= 0) break;
            discount += saving * times;
            for (int i : row) {
                left[i] -= set[i] * times;
                taken[i] += set[i] * times;
            }
        }
        return shared(discount, lines, taken);
    }

    /** How many pieces of each line go into the next set, or null when there are not enough. */
    private long[] oneSet(List<Goods> lines, List<Integer> row, long[] left) {
        long[] set = new long[lines.size()];
        for (Part part : sets) {
            long missing = part.qty();
            for (int i : row) {
                if (!part.takes(lines.get(i))) continue;
                long pieces = Math.min(missing, left[i] - set[i]);
                set[i] += pieces;
                missing -= pieces;
            }
            if (missing > 0) return null;
        }
        return set;
    }

    /**
     * Splits a discount over all pieces that took part, the paid ones too, by what they cost. A customer who later
     * returns one of them then gets back what it really cost, and each line bears VAT on what was paid for it.
     */
    private static long[] shared(long discount, List<Goods> lines, long[] taken) {
        long[] cost = new long[lines.size()];
        long all = 0;
        for (int i = 0; i < cost.length; i++) {
            cost[i] = taken[i] * lines.get(i).unit();
            all += cost[i];
        }
        long[] shares = Amounts.split(Math.min(discount, all), cost);
        for (int i = 0; i < shares.length; i++) if (taken[i] == 0) shares[i] = NOT_TAKEN;
        return shares;
    }

    private boolean covers(Goods line) {
        return items.isEmpty() && groups.isEmpty() || items.contains(line.item()) || groups.contains(line.group());
    }

    private static List<Integer> dearestFirst(List<Goods> lines, ToLongFunction<Goods> price, long[] own) {
        List<Integer> row = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) row.add(i);
        row.sort((a, b) -> {   // stable: otherwise the order of the lines, which does not come from the cart
            int byPrice = Long.compare(price.applyAsLong(lines.get(b)), price.applyAsLong(lines.get(a)));
            return byPrice != 0 ? byPrice : Long.compare(own[a], own[b]);
        });
        return row;
    }
}
