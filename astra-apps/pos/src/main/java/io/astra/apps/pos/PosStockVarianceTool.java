package io.astra.apps.pos;

import io.astra.spi.ai.McpTool;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import io.astra.spi.stock.StockLedger;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * MCP tool: what stock counts found against what the stock ledger expected, and the documents that moved those items
 * since they were counted before. The sales say what they took themselves: a recipe may have changed since.
 *
 * <p>It needs recipes and stock documents, which the role {@code release-bot} may not read, so it is for people who ask
 * with their own account.
 */
@ApplicationScoped
public class PosStockVarianceTool implements McpTool {

    private static final String COUNT = "StockCount";
    private static final String ENTRY = "StockEntry";
    private static final String RECIPE = "Recipe";

    static final int MOST_DAYS = 90;
    /** Sales and returns read for one answer, the newest first. */
    static final int MOST_RECEIPTS = 20_000;
    private static final int MOST_COUNTS = 500;
    private static final int MOST_ENTRIES = 2_000;
    private static final int MOST_RECIPES = 2_000;
    private static final int MOST_ITEMS = 30;
    private static final int MOST_LISTED = 10;
    private static final int CHUNK = 500;

    @Inject DocumentService docs;
    @Inject BusinessClock clock;
    @Inject StockLedger ledger;

    @Override public String name() { return "pos_stock_variance"; }

    @Override public String description() {
        return "Expected against counted stock, for one StockCount or for all counts of a warehouse in a period, with what lies behind each difference: how much sales took of the item since "
                + "it was last counted, by the thing sold, with its recipe and receipts; goods received, issued (waste, staff meals) or transferred, also by documents cancelled later, with what the cancellation took back; stock documents never submitted; and "
                + "sales whose ingredients were not taken from stock because a recipe is missing or the ledger refused. Differences are in stock units, below zero when goods are missing. "
                + "The tool states facts and no causes: say what is a guess of yours, and do not accuse anybody. At most " + MOST_DAYS + " days. Needs an account that may read recipes and stock documents; an agent's own account may not.";
    }

    @Override public Map<String, Object> inputSchema() {
        return Map.of("type", "object", "properties", Map.of(
                "count", Map.of("type", "string", "description", "name of a StockCount, e.g. STC-2612-00001; leave out the other arguments then"),
                "warehouse", Map.of("type", "string", "description", "or a warehouse code, with from and to"),
                "from", Map.of("type", "string", "description", "first day of the period, YYYY-MM-DD"),
                "to", Map.of("type", "string", "description", "last day of the period, YYYY-MM-DD (default today)")));
    }

    @Override public List<String> reads() { return List.of(COUNT, ENTRY, RECIPE, Pos.SHIFT, Pos.SALE, Pos.COST, "Item"); }

    /** The counts to explain, and all submitted ones of the warehouse that may tell when an item was counted before. */
    private record Scope(String warehouse, List<Document> counts, List<Document> known, boolean countsCut) { }

    /** The time in which something moved the items shown: from the first of their previous counts to the last of these. */
    private record Span(Instant from, Instant until) { }

    /** What sales of one thing took of one item, less what returns brought back. */
    private static final class Taken {

        private BigDecimal quantity = BigDecimal.ZERO;
        private int pieces;
        private final Evidence receipts = new Evidence();
    }

    private static final class Gap {

        private BigDecimal quantity = BigDecimal.ZERO;
        private boolean quantityKnown = true;
        private final Evidence receipts = new Evidence();
    }

    private static final class Item {

        private final List<Map<String, Object>> counts = new ArrayList<>();
        private BigDecimal difference = BigDecimal.ZERO;
        private BigDecimal value = BigDecimal.ZERO;
        private Instant since;
        private Instant until;
        private String previousCount;
        private final Map<String, Taken> sold = new TreeMap<>();
        private final Map<String, Gap> notTaken = new TreeMap<>();
        private final List<Map<String, Object>> entries = new ArrayList<>();
        private int entriesInAll;
        private final List<Map<String, Object>> drafts = new ArrayList<>();
    }

    @Override public Object call(Map<String, Object> args) {
        Scope scope = scope(args);
        Map<String, Item> all = new TreeMap<>();
        for (Document count : scope.counts()) addCount(count, all);
        int right = (int) all.values().stream().filter(i -> i.difference.signum() == 0 && i.counts.stream().allMatch(c -> ((BigDecimal) c.get("difference")).signum() == 0)).count();
        Map<String, Item> items = new LinkedHashMap<>();
        all.entrySet().stream().filter(e -> e.getValue().counts.stream().anyMatch(c -> ((BigDecimal) c.get("difference")).signum() != 0))
                .sorted(Comparator.comparing((Map.Entry<String, Item> e) -> e.getValue().value.abs()).thenComparing(e -> e.getValue().difference.abs()).reversed())
                .limit(MOST_ITEMS).forEach(e -> items.put(e.getKey(), e.getValue()));
        items.forEach((name, item) -> findSpan(name, item, scope));
        Span span = new Span(items.values().stream().map(i -> i.since).min(Comparator.naturalOrder()).orElse(null),
                items.values().stream().map(i -> i.until).max(Comparator.naturalOrder()).orElse(null));

        Map<String, Evidence> incomplete = new TreeMap<>();
        boolean cut = !items.isEmpty() && addSales(items, scope, span, incomplete);
        boolean entriesCut = !items.isEmpty() && addDocuments(items, scope, span);
        List<Document> recipes = items.isEmpty() ? List.of() : docs.findTogether(List.of(
                new Selection(RECIPE, Map.of("docstatus", "1", "active", "true"), List.of("item", "size", "yield", "ingredients"), MOST_RECIPES))).getFirst();
        Map<String, Document> masters = docs.getAll("Item", items.keySet());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("about_texts", Evidence.ABOUT_TEXTS);
        out.put("warehouse", scope.warehouse());
        out.put("counts", scope.counts().stream().map(c -> PosShiftExplainTool.with(new LinkedHashMap<>(), "count", c.name(), "state", c.docstatus() == 1 ? "submitted" : "draft",
                "date", c.getString("posting_date"))).toList());
        if (scope.counts().stream().anyMatch(c -> c.docstatus() == 0)) {
            out.put("draft_note", "A draft shows the stock as it was when the count was last saved; submitting it works the difference out again.");
        }
        out.put("items_counted_right", right);
        out.put("items", items.entrySet().stream().map(e -> answer(e.getKey(), e.getValue(), masters.get(e.getKey()), recipes)).toList());
        int leftOut = all.size() - right - items.size();
        if (leftOut > 0) out.put("items_left_out", leftOut);
        Map<String, Object> notInFull = new LinkedHashMap<>();
        incomplete.forEach((what, receipts) -> notInFull.put(what, receipts.counted()));
        out.put("sales_not_taken_from_stock_in_full", notInFull);
        out.put("cut_short", cut || entriesCut || scope.countsCut());
        if (cut) out.put("cut_short_note", "Only the newest " + MOST_RECEIPTS + " receipts were read, so earlier sales are missing from what sales took.");
        if (entriesCut) out.put("cut_short_entries_note", "Only the newest " + MOST_ENTRIES + " stock documents were read.");
        if (scope.countsCut()) out.put("cut_short_counts_note", "Only the newest " + MOST_COUNTS + " counts of the warehouse were read.");
        return out;
    }

    // --- Which counts ---

    private Scope scope(Map<String, Object> args) {
        boolean one = !Pos.blank(args.get("count"));
        if (one == !Pos.blank(args.get("warehouse")) || one && !(Pos.blank(args.get("from")) && Pos.blank(args.get("to")))) {
            throw new InvalidArgumentException(Message.of("pos.agent.count-or-period"));
        }
        if (one) {
            String name = args.get("count").toString();
            Document count = docs.get(COUNT, name).filter(c -> c.docstatus() != 2)   // a cancelled one was taken back
                    .orElseThrow(() -> new InvalidArgumentException(Message.of("doc.not-found", "doctype", COUNT, "name", name)));
            String warehouse = count.getString("warehouse");
            List<Document> known = counts(warehouse);
            return new Scope(warehouse, List.of(count), submittedCounts(known), known.size() > MOST_COUNTS);
        }
        LocalDate from = date(args, "from");
        LocalDate to = Pos.blank(args.get("to")) ? clock.today() : date(args, "to");
        if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= MOST_DAYS) {
            throw new InvalidArgumentException(Message.of("pos.agent.period-invalid", "field", "from", "max", MOST_DAYS));
        }
        String warehouse = args.get("warehouse").toString();
        List<Document> known = counts(warehouse);
        List<Document> counts = submittedCounts(known).stream().filter(c -> {
            LocalDate day = LocalDate.parse(c.getString("posting_date"));
            return !day.isBefore(from) && !day.isAfter(to);
        }).toList();
        return new Scope(warehouse, counts, submittedCounts(known), known.size() > MOST_COUNTS);
    }

    private static List<Document> submittedCounts(List<Document> found) { return found.subList(0, Math.min(found.size(), MOST_COUNTS)); }

    private static LocalDate date(Map<String, Object> args, String field) {
        try {
            if (!Pos.blank(args.get(field)) && args.get(field).toString().length() == 10) return LocalDate.parse(args.get(field).toString());
        } catch (DateTimeParseException notADate) {
            // refused below like a missing one
        }
        throw new InvalidArgumentException(Message.of("pos.agent.date-invalid", "field", field));
    }

    /** Submitted counts of the warehouse, the newest first. */
    private List<Document> counts(String warehouse) {
        return docs.findTogether(List.of(new Selection(COUNT, Map.of("warehouse", warehouse, "docstatus", "1"), List.of("posting_date", "warehouse", "items"), MOST_COUNTS + 1))).getFirst();
    }

    /** An item counted in several units has its figures on its first row, in stock units. */
    private static void addCount(Document count, Map<String, Item> items) {
        for (Document.Row row : count.rows("items")) {
            if (Pos.blank(row.get("difference"))) continue;
            BigDecimal difference = Pos.number(row.get("difference"));
            BigDecimal expected = Pos.number(row.get("expected_qty"));
            Item item = items.computeIfAbsent(row.getString("item"), i -> new Item());
            Map<String, Object> found = new LinkedHashMap<>();
            found.put("count", count.name());
            found.put("expected", Evidence.number(expected));
            found.put("counted", Evidence.number(expected.add(difference)));
            found.put("difference", Evidence.number(difference));
            if (!Pos.blank(row.get("value"))) {
                found.put("value", Evidence.number(Pos.number(row.get("value"))));
                item.value = item.value.add(Pos.number(row.get("value")));
            }
            item.counts.add(found);
            item.difference = item.difference.add(difference);
        }
    }

    /** What was expected goes back to the time that somebody counted the item before; nothing after the last count explains it. */
    private static void findSpan(String name, Item item, Scope scope) {
        // A submitted count was changed last when it was submitted; a draft shows the stock of when it was saved.
        List<Instant> shown = scope.counts().stream().filter(c -> counts(c, name)).map(Document::modifiedAt).sorted().toList();
        item.until = shown.getLast();
        item.since = shown.getFirst().minus(MOST_DAYS, ChronoUnit.DAYS);
        for (Document earlier : scope.known()) {
            if (!earlier.modifiedAt().isBefore(shown.getFirst()) || !counts(earlier, name)) continue;
            item.previousCount = earlier.name();
            if (earlier.modifiedAt().isAfter(item.since)) item.since = earlier.modifiedAt();
            return;
        }
    }

    private static boolean counts(Document count, String item) { return count.rows("items").stream().anyMatch(row -> item.equals(row.getString("item"))); }

    /** Whether it moved the item after the previous count and before the last one shown. */
    private static boolean within(Instant moment, Item item) { return !moment.isBefore(item.since) && moment.isBefore(item.until); }

    // --- What moved ---

    /**
     * Day by day, so that memory holds the receipts of one day only. A receipt's PosSaleCost is written when its stock is
     * posted, so its creation is the moment that the goods left.
     *
     * @return whether older receipts were left out
     */
    private boolean addSales(Map<String, Item> items, Scope scope, Span span, Map<String, Evidence> incomplete) {
        Instant since = span.from();
        Map<String, String> warehouses = new HashMap<>();   // of shifts
        int read = 0;
        for (Instant until = span.until(); until.isAfter(since); until = until.minus(Duration.ofDays(1))) {
            Instant start = until.minus(Duration.ofDays(1)).isBefore(since) ? since : until.minus(Duration.ofDays(1));
            int left = MOST_RECEIPTS - read;
            List<Document> costs = docs.findTogether(List.of(new Selection(Pos.COST, Map.of("created_at__gte", start.toString(), "created_at__lt", until.toString()),
                    List.of("sale", "shift", "stock_check", "rows", "gaps"), left + 1))).getFirst();
            boolean cut = costs.size() > left;
            if (cut) costs = costs.subList(0, left);
            read += costs.size();
            List<String> unseen = costs.stream().map(c -> c.getString("shift")).distinct().filter(s -> !warehouses.containsKey(s)).toList();
            docs.getAll(Pos.SHIFT, unseen).forEach((name, shift) -> warehouses.put(name, shift.getString("warehouse")));
            List<Document> here = costs.stream().filter(c -> scope.warehouse().equals(warehouses.get(c.getString("shift")))).toList();
            for (int i = 0; i < here.size(); i += CHUNK) {
                List<Document> some = here.subList(i, Math.min(here.size(), i + CHUNK));
                Map<String, Document> sales = docs.getAll(Pos.SALE, some.stream().map(c -> c.getString("sale")).toList());
                for (Document cost : some) if (sales.containsKey(cost.getString("sale"))) addReceipt(cost, sales.get(cost.getString("sale")), items, incomplete);
            }
            if (cut) return true;
        }
        return false;
    }

    private static void addReceipt(Document cost, Document sale, Map<String, Item> items, Map<String, Evidence> incomplete) {
        boolean isReturn = PosSaleHook.isReturn(sale);
        Map<String, Document.Row> lines = new HashMap<>();
        for (Document.Row line : sale.rows("lines")) lines.put(line.id(), line);
        Map<Taken, List<String>> touched = new IdentityHashMap<>();
        for (Document.Row row : cost.rows("rows")) {
            Item item = items.get(row.getString("item"));
            Document.Row line = lines.get(row.getString("line"));
            if (item == null || line == null || !within(cost.createdAt(), item) || !"Movement".equals(row.getString("kind"))) continue;
            Taken taken = item.sold.computeIfAbsent(line.getString("item"), s -> new Taken());
            taken.quantity = taken.quantity.subtract(Pos.number(row.get("quantity")));   // below zero when it left
            List<String> counted = touched.computeIfAbsent(taken, t -> new ArrayList<>());
            if (counted.isEmpty()) taken.receipts.add(sale.name());
            if (!counted.contains(line.id())) taken.pieces += isReturn ? -SaleForm.quantity(line) : SaleForm.quantity(line);
            counted.add(line.id());
        }
        for (Document.Row row : cost.rows("gaps")) {
            Item item = items.get(row.getString("item"));
            if (item == null) {
                if (!isReturn) incomplete.computeIfAbsent(row.getString("item") + ": " + row.getString("reason"), k -> new Evidence()).add(sale.name());
                continue;
            }
            if (!within(cost.createdAt(), item)) continue;
            Gap gap = item.notTaken.computeIfAbsent(row.getString("reason") + (isReturn ? " (return)" : ""), r -> new Gap());
            if (Pos.blank(row.get("quantity"))) gap.quantityKnown = false;
            else gap.quantity = gap.quantity.add(Pos.number(row.get("quantity")));
            gap.receipts.add(sale.name());
        }
    }

    /**
     * Stock documents, also cancelled ones: the expected stock contains what they moved until they were cancelled, and what
     * that took back. A cancelled count moved the difference it had found. Drafts moved nothing and are listed apart.
     *
     * @return whether older ones were left out
     */
    private boolean addDocuments(Map<String, Item> items, Scope scope, Span span) {
        String from = span.from().toString();
        List<String> fields = List.of("purpose", "posting_date", "warehouse", "target_warehouse", "reason", "note", "items");
        // One cancelled after the time may have moved goods within it, so there is no end to when it was cancelled.
        List<List<Document>> found = docs.findTogether(List.of(
                new Selection(ENTRY, Map.of("docstatus", "1", "modified_at__gte", from, "modified_at__lt", span.until().toString()), fields, MOST_ENTRIES + 1),
                new Selection(ENTRY, Map.of("docstatus", "2", "modified_at__gte", from), fields, MOST_ENTRIES + 1),
                new Selection(ENTRY, Map.of("docstatus", "0", "created_at__gte", from, "created_at__lt", span.until().toString()), fields, MOST_ENTRIES + 1),
                new Selection(COUNT, Map.of("docstatus", "2", "modified_at__gte", from), List.of("posting_date", "warehouse", "items"), MOST_ENTRIES + 1)));
        Map<String, Instant> posted = new HashMap<>(ledger.postedAt(ENTRY, found.get(1).stream().map(Document::name).toList()));
        posted.putAll(ledger.postedAt(COUNT, found.get(3).stream().map(Document::name).toList()));
        for (List<Document> list : found) {
            for (Document document : list.subList(0, Math.min(list.size(), MOST_ENTRIES))) moved(document, scope.warehouse(), items).forEach((name, movement) -> {
                Item item = items.get(name);
                BigDecimal quantity = movement;
                Map<String, Object> shown = PosShiftExplainTool.with(new LinkedHashMap<>(), "document", document.name(),
                        "purpose", document.doctype().equals(COUNT) ? "Count" : document.getString("purpose"), "date", document.getString("posting_date"));
                boolean show = switch (document.docstatus()) {
                    case 0 -> document.createdAt().isBefore(item.until);
                    case 1 -> within(document.modifiedAt(), item);
                    default -> {
                        boolean before = !posted.containsKey(document.name()) || !within(posted.get(document.name()), item);
                        boolean takenBack = within(document.modifiedAt(), item);
                        shown.put("cancelled_at", document.modifiedAt().toString());
                        if (takenBack) shown.put("taken_back", Evidence.number(quantity.negate()));
                        if (before) quantity = BigDecimal.ZERO;   // it moved the goods outside the time
                        yield takenBack || !before;
                    }
                };
                if (!show) return;
                shown.put("quantity", Evidence.number(quantity));
                PosShiftExplainTool.with(shown, "reason", Evidence.quoted(document.get("reason")), "note", Evidence.quoted(document.get("note")));
                if (document.docstatus() == 0) {
                    if (item.drafts.size() < MOST_LISTED) item.drafts.add(shown);
                } else if (item.entriesInAll++ < MOST_LISTED) {
                    item.entries.add(shown);
                }
            });
        }
        return found.stream().anyMatch(list -> list.size() > MOST_ENTRIES);
    }

    /** What a stock document or a count moves in the warehouse, by item, for the items asked about. */
    private static Map<String, BigDecimal> moved(Document document, String warehouse, Map<String, Item> items) {
        Map<String, BigDecimal> out = new HashMap<>();
        boolean count = document.doctype().equals(COUNT);
        boolean here = warehouse.equals(document.getString("warehouse"));
        if (!here && (count || !warehouse.equals(document.getString("target_warehouse")))) return out;
        boolean in = !here || "Receipt".equals(document.getString("purpose"));
        for (Document.Row row : document.rows("items")) {
            Object quantity = row.get(count ? "difference" : "stock_qty");
            if (!items.containsKey(row.getString("item")) || Pos.blank(quantity)) continue;
            out.merge(row.getString("item"), count || in ? Pos.number(quantity) : Pos.number(quantity).negate(), BigDecimal::add);
        }
        return out;
    }

    // --- The answer ---

    private static Map<String, Object> answer(String name, Item item, Document master, Collection<Document> recipes) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("item", name);
        if (master != null) out.put("unit", master.getString("stock_unit"));
        out.put("difference", Evidence.number(item.difference));
        out.put("value_of_difference", Evidence.number(item.value));
        out.put("found_by", item.counts);
        out.put("movements_since", item.since.toString());
        out.put("movements_until", item.until.toString());
        out.put("counted_before_by", item.previousCount == null ? "no earlier count" : item.previousCount);

        BigDecimal taken = item.sold.values().stream().map(t -> t.quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> sales = new LinkedHashMap<>();
        sales.put("quantity", Evidence.number(taken));
        if (taken.signum() > 0) sales.put("difference_in_percent_of_it", Evidence.number(item.difference.movePointRight(2).divide(taken, 2, RoundingMode.HALF_UP)));
        sales.put("by_item_sold", item.sold.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<String, Taken> e) -> e.getValue().quantity).reversed()).limit(MOST_LISTED).map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("item", e.getKey());
                    m.put("pieces", e.getValue().pieces);
                    m.put("took", Evidence.number(e.getValue().quantity));
                    m.put("receipts", e.getValue().receipts.counted());
                    List<Map<String, Object>> used = recipes.stream().filter(r -> e.getKey().equals(r.getString("item"))).flatMap(r -> ingredient(r, name, item.since).stream()).toList();
                    if (!used.isEmpty()) m.put("recipes_now", used);
                    return m;
                }).toList());
        if (item.sold.size() > MOST_LISTED) sales.put("items_sold_in_all", item.sold.size());
        out.put("taken_by_sales", sales);
        out.put("stock_documents", item.entries);
        if (item.entriesInAll > item.entries.size()) out.put("stock_documents_in_all", item.entriesInAll);
        out.put("stock_documents_never_submitted", item.drafts);
        Map<String, Object> gaps = new LinkedHashMap<>();
        item.notTaken.forEach((reason, gap) -> {
            Map<String, Object> m = gap.receipts.counted();
            m.put("quantity", gap.quantityKnown ? Evidence.number(gap.quantity) : "not known");
            gaps.put(reason, m);
        });
        out.put("sold_but_not_taken_from_stock", gaps);
        return out;
    }

    /** What the recipe asks for of the ingredient; one submitted within the time means that earlier sales took another quantity. */
    private static List<Map<String, Object>> ingredient(Document recipe, String item, Instant since) {
        return recipe.rows("ingredients").stream().filter(row -> item.equals(row.getString("item"))).map(row -> {
            Map<String, Object> m = PosShiftExplainTool.with(new LinkedHashMap<>(), "recipe", recipe.name(), "size", Pos.blank(recipe.get("size")) ? null : recipe.getString("size"),
                    "quantity", row.get("quantity"), "unit", row.getString("unit"), "waste_percent", row.get("waste_percent"), "makes", recipe.get("yield"));
            if (!recipe.modifiedAt().isBefore(since)) m.put("in_use_since", recipe.modifiedAt().toString());
            return m;
        }).toList();
    }
}
