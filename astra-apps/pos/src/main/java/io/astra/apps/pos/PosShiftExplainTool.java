package io.astra.apps.pos;

import io.astra.spi.ai.McpTool;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * MCP tool: the facts about one shift, each with the documents that show it. What they mean is for the model to say and
 * for a person to decide.
 *
 * <p>A cashier counts the drawer without being told what should be in it, and it can be counted again until the shift is
 * closed. Until then the answer therefore holds no amount from which that could be worked out, whoever asks: they may be
 * standing beside the cashier. Once somebody has counted, it says whether the count is right, and nothing of how much.
 */
@ApplicationScoped
public class PosShiftExplainTool implements McpTool {

    private static final int MOST_LISTED = 20;
    private static final int MOST_GAPS = 10;
    private static final int MOST_REVIEWS = 10;

    @Inject DocumentService docs;
    @Inject Caller caller;

    @Override public String name() { return "pos_shift_explain"; }

    @Override public String description() {
        return "Facts about one point-of-sale shift for whoever looks into it: receipts and totals, expected and counted cash with the difference, how often a count was recorded, returns, "
                + "sales whose price could not be confirmed (price_check OldBook: right by a menu that had been replaced before the shift was opened, as a till can have that was long without a connection), late sales and sales made after closing, times that do not fit the device's clock or the shift, receipts that somebody other than the cashier sent, receipts never submitted, and stock that was not taken. "
                + "sold_without_recipe are receipts with goods that are neither kept in stock nor have a recipe: nothing should have been taken for them, and they are no reason for a review. "
                + "Every figure names the documents behind it; name them when you report it. While the shift is open, amounts that would give away the expected cash "
                + "are left out; once it is counted, the answer says only whether there is a difference. The tool states facts and no causes: say what is a guess of yours, and do not accuse anybody. recorded_by is the account that saved a count, which does not prove that this person counted the cash.";
    }

    @Override public Map<String, Object> inputSchema() {
        return Map.of("type", "object", "properties", Map.of("shift", Map.of("type", "string", "description", "name of the PosShift, e.g. SHF-2612-00001")), "required", List.of("shift"));
    }

    @Override public List<String> reads() { return List.of(Pos.SHIFT, Pos.SALE, Pos.COST, Pos.SHIFT_REVIEW); }

    @Override public Object call(Map<String, Object> args) {
        if (Pos.blank(args.get("shift"))) throw new InvalidArgumentException(Message.of("doctype.field.required", "field", "shift"));
        String name = args.get("shift").toString();
        Document shift = docs.get(Pos.SHIFT, name).orElseThrow(() -> new InvalidArgumentException(Message.of("doc.not-found", "doctype", Pos.SHIFT, "name", name)));
        List<List<Document>> found = docs.findTogether(List.of(
                new Selection(Pos.SALE, Map.of("shift", name, "docstatus", "1"), List.of("receipt_number", "printed_number", "kind", "original", "total", "tax", "payments", "device_time",
                        "clock_offset", "received_at", "time_differs", "late", "after_closing", "price_check", "book_total", "price_book", "sent_by", "submitted_by"), Pos.MOST_RECEIPTS + 1),
                new Selection(Pos.SALE, Map.of("shift", name, "docstatus", "0"), List.of("receipt_number", "kind", "device_time", "total", "payments", "submitted_by"), Pos.MOST_RECEIPTS),
                new Selection(Pos.COST, Map.of("shift", name), List.of("sale", "stock_check", "refusal", "gaps"), Pos.MOST_RECEIPTS + 1),
                new Selection(Pos.SHIFT_REVIEW, Map.of("shift", name, "docstatus", "1"), List.of("note", "reviewer", "reviewed_at"), MOST_REVIEWS)));
        List<Document> receipts = found.get(0);
        boolean cut = receipts.size() > Pos.MOST_RECEIPTS || found.get(2).size() > Pos.MOST_RECEIPTS;
        boolean closed = shift.docstatus() == 1;
        boolean counted = closed || !Pos.blank(shift.get("counted_cash")) && !Pos.blank(shift.get("counted_receipts"))
                && Pos.number(shift.get("counted_receipts")).intValueExact() == receipts.size();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("about_texts", Evidence.ABOUT_TEXTS);
        out.put("shift", shift(shift, closed));
        if (cut) out.put("cut_short", "The shift has more than " + Pos.MOST_RECEIPTS + " receipts; the figures cover the newest of them only.");
        if (!closed) out.put("withheld", "The shift is open. Expected cash, the difference and every amount that would tell them are left out until it is closed.");
        List<Document> inTime = receipts.stream().filter(r -> !Pos.yes(r.get("late"))).toList();
        out.put("receipts", receipts(inTime, closed));
        out.put("cash", cash(shift, inTime, closed, counted));
        out.put("returns", listed(receipts, PosSaleHook::isReturn, r -> with(receipt(r, closed), "original", r.getString("original"), "made_by", r.owner())));
        out.put("price_mismatches", listed(receipts, ShiftPosting::priceToCheck, r -> mismatch(r, closed)));
        out.put("late_sales", listed(receipts, r -> Pos.yes(r.get("late")) && !Pos.yes(r.get("after_closing")), r -> receipt(r, closed)));
        out.put("sales_made_after_closing", listed(receipts, r -> Pos.yes(r.get("after_closing")), r -> receipt(r, closed)));
        out.put("times_to_check", listed(receipts, ShiftPosting::timeToCheck,
                r -> with(receipt(r, false), "received_at", r.getString("received_at"), "device_clock_ahead_seconds", r.get("clock_offset"))));
        out.put("sent_by_somebody_else", listed(receipts, r -> !Pos.blank(r.get("sent_by")) || !Pos.blank(r.get("submitted_by")),
                r -> with(receipt(r, closed), "kind", r.getString("kind"), "sent_by", r.getString("sent_by"))));
        // A return without a payment was only looked at.
        out.put("never_submitted", listed(found.get(1), r -> !PosSaleHook.isReturn(r) || !r.rows("payments").isEmpty(), r -> receipt(r, closed)));
        List<Document> notTaken = found.get(2).stream().filter(ShiftPosting::stockOpen).toList();
        List<Document> withoutRecipe = found.get(2).stream().filter(ShiftPosting::withoutRecipe).toList();
        // What a sale should have taken tells what a drink is made of.
        out.put("stock_not_taken", Pos.readsCosts(caller) ? listed(notTaken, c -> true, PosShiftExplainTool::gaps) : receiptsOnly(notTaken));
        if (Pos.readsCosts(caller)) {
            out.put("sold_without_recipe", listed(withoutRecipe, c -> true, PosShiftExplainTool::gaps));
        } else {
            Evidence receiptsWithout = new Evidence();
            withoutRecipe.forEach(c -> receiptsWithout.add(c.getString("sale")));
            out.put("sold_without_recipe", receiptsWithout.counted());
        }
        out.put("reviews", found.get(3).stream().map(r -> with(new LinkedHashMap<>(Map.of("review", r.name())), "reviewer", r.getString("reviewer"),
                "reviewed_at", r.getString("reviewed_at"), "note", Evidence.quoted(r.get("note")))).toList());
        return out;
    }

    private static Map<String, Object> shift(Document shift, boolean closed) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", shift.name());
        out.put("state", closed ? "closed" : "open");
        for (String field : List.of("register", "store", "business_date", "cashier", "opened_at", "price_book", "closed_by", "closed_at")) with(out, field, shift.getString(field));
        out.put("needs_review", Pos.yes(shift.get("needs_review")));
        return out;
    }

    /** What the voucher of the shift is made of: all receipts but the late ones, which have vouchers of their own. */
    private static Map<String, Object> receipts(List<Document> inTime, boolean amounts) {
        Evidence sales = new Evidence();
        Evidence returns = new Evidence();
        Evidence bank = new Evidence();
        for (Document r : inTime) {
            (PosSaleHook.isReturn(r) ? returns : sales).add(r.name());
            if (ShiftPosting.receipt(r).bank().signum() != 0) bank.add(r.name());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sales", sales.counted());
        out.put("returns", returns.counted());
        if (!amounts) return out;
        ShiftTotals totals = ShiftTotals.of(inTime.stream().map(ShiftPosting::receipt).toList(), List.of());
        if (sales.count() > 0) out.put("sold_vat_included", sales.figure(totals.salesTotal()));
        if (returns.count() > 0) out.put("given_back_vat_included", returns.figure(totals.returnsTotal()));
        if (bank.count() > 0) out.put("vietqr_received_less_sent_back", bank.figure(totals.bank()));
        return out;
    }

    private static Map<String, Object> cash(Document shift, List<Document> inTime, boolean closed, boolean counted) {
        Evidence itself = Evidence.of(shift.name());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("opening_cash", itself.figure(Pos.number(shift.get("opening_cash"))));
        out.put("counts_recorded", itself.figure(Pos.blank(shift.get("counts")) ? 0 : Pos.number(shift.get("counts")).intValueExact()));
        if (!Pos.blank(shift.get("first_count"))) {
            out.put("first_count", with(itself.figure(Pos.number(shift.get("first_count"))), "recorded_by", by(shift, "first_counted_by")));
        }
        if (!Pos.blank(shift.get("counted_cash"))) {
            Map<String, Object> last = with(itself.figure(Pos.number(shift.get("counted_cash"))), "recorded_by", by(shift, "counted_by"));
            if (!counted) last.put("void", "Receipts were added after this count.");
            out.put("last_count", last);
        }
        if (!counted) return out;
        if (!closed) {
            BigDecimal expected = ShiftTotals.of(inTime.stream().map(ShiftPosting::receipt).toList(), List.of()).expectedCash(Pos.number(shift.get("opening_cash")));
            out.put("count_differs_from_expected", itself.figure(expected.compareTo(Pos.number(shift.get("counted_cash"))) != 0));
            return out;
        }
        Evidence basis = Evidence.of(shift.name());
        inTime.stream().filter(r -> ShiftPosting.receipt(r).cash().signum() != 0).forEach(r -> basis.add(r.name()));
        out.put("expected_cash", basis.figure(Pos.number(shift.get("expected_cash"))));
        out.put("counted_less_expected", itself.figure(Pos.number(shift.get("cash_difference"))));
        for (String field : List.of("late_cash", "after_cash")) {   // not in what was expected, and perhaps what explains a surplus
            if (!Pos.blank(shift.get(field))) out.put(field.equals("late_cash") ? "cash_of_late_sales" : "cash_of_sales_after_closing", itself.figure(Pos.number(shift.get(field))));
        }
        return out;
    }

    /** Shifts from before the shift kept it do not say. */
    private static String by(Document shift, String field) { return Pos.blank(shift.get(field)) ? "not recorded" : shift.getString(field); }

    private static Map<String, Object> receipt(Document r, boolean amount) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("receipt", r.name());
        out.put("receipt_number", r.getString("receipt_number"));
        with(out, "device_time", r.getString("device_time"), "submitted_by", r.getString("submitted_by"));   // only when it was not who wrote it
        if (amount && !Pos.blank(r.get("total"))) out.put("total", Evidence.number(Pos.number(r.get("total"))));
        return out;
    }

    private static Map<String, Object> mismatch(Document r, boolean amount) {
        Map<String, Object> out = with(receipt(r, amount), "price_check", r.getString("price_check"));
        if (!Pos.blank(r.get("book_total"))) out.put("charged_less_book", Evidence.number(Pos.number(r.get("total")).subtract(Pos.number(r.get("book_total")))));
        return with(out, "price_book", Evidence.quoted(r.get("price_book")));
    }

    /** How many receipts there are of each kind of trouble, and which, but no item, quantity or reason of the ledger. */
    private static Map<String, Object> receiptsOnly(List<Document> costs) {
        Map<String, Evidence> byCheck = new TreeMap<>();
        for (Document cost : costs) byCheck.computeIfAbsent(cost.getString("stock_check"), c -> new Evidence()).add(cost.getString("sale"));
        Map<String, Object> out = new LinkedHashMap<>();
        byCheck.forEach((check, receipts) -> out.put(check, receipts.counted()));
        return out;
    }

    private static Map<String, Object> gaps(Document cost) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("receipt", cost.getString("sale"));
        out.put("cost", cost.name());
        out.put("stock_check", cost.getString("stock_check"));
        List<Document.Row> gaps = cost.rows("gaps");
        out.put("gaps", gaps.stream().limit(MOST_GAPS).map(g -> with(new LinkedHashMap<>(), "item", g.getString("item"), "reason", g.getString("reason"),
                "quantity", g.getString("quantity"), "unit", g.getString("unit"))).toList());
        if (gaps.size() > MOST_GAPS) out.put("gaps_in_all", gaps.size());
        return with(out, "refusal", Evidence.quoted(cost.get("refusal")));
    }

    /** All that fit, counted, and the first of them with their details. */
    private static Map<String, Object> listed(List<Document> documents, Predicate<Document> which, Function<Document, Map<String, Object>> details) {
        int count = 0;
        List<Map<String, Object>> shown = new ArrayList<>();
        for (Document d : documents) {
            if (!which.test(d)) continue;
            if (count++ < MOST_LISTED) shown.add(details.apply(d));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", count);
        out.put("list", shown);
        return out;
    }

    /** Adds the pairs that have a value. */
    static Map<String, Object> with(Map<String, Object> out, Object... namesAndValues) {
        for (int i = 0; i < namesAndValues.length; i += 2) if (namesAndValues[i + 1] != null) out.put(namesAndValues[i].toString(), namesAndValues[i + 1]);
        return out;
    }
}
