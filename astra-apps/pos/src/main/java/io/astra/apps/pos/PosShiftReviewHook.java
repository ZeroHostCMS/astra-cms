package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

/**
 * Somebody looked at a closed shift that was marked for review, and says what they found. Submitting clears the mark.
 *
 * <p>The mark stands for sales that arrived late, and another one may arrive meanwhile. When it is saved, a review therefore
 * notes how many there were, and submitting it holds the shift alone, as a late sale does, and compares. Either the sale
 * comes first, and the review is refused because nobody has looked at that one, or the review comes first, and the sale
 * sets the mark again. The shift is the only document it holds, so it never waits for one while a sale waits for it.
 */
@ApplicationScoped
public class PosShiftReviewHook implements DocLifecycleHook {

    private static final List<String> ARRIVED = List.of("late_sales", "after_sales");

    /** Why the shift is marked, besides what arrived: shown to whoever reviews it. These change only when a late sale arrives. */
    private static final List<String> REASONS = List.of("prices_to_check", "times_to_check", "stock_open", "drafts");

    @Inject DocumentService docs;
    @Inject BusinessClock clock;
    @Inject Caller caller;

    @Override
    public String doctype() { return Pos.SHIFT_REVIEW; }

    @Override
    public void beforeSave(Document review) {
        if (Pos.blank(review.get("shift"))) throw DocValidationException.of("doctype.field.required", "field", "shift");
        docs.get(Pos.SHIFT, review.getString("shift")).ifPresent(shift -> {   // the kernel reports a Link that leads nowhere
            requireMarked(shift);
            for (String field : ARRIVED) review.set(field, count(shift, field));
            for (String field : REASONS) review.set(field, count(shift, field));
        });
    }

    @Override
    public void onSubmit(Document review) {
        if (Pos.isAgent(caller)) throw new LocalizedException(403, Message.of("pos.review.agent-reviews"));
        String name = review.getString("shift");
        docs.takeTurn(Pos.SHIFT, name, LockMode.EXCLUSIVE);
        docs.lock(Pos.SHIFT, name, LockMode.EXCLUSIVE);
        Document shift = docs.get(Pos.SHIFT, name).orElseThrow();
        requireMarked(shift);
        for (String field : ARRIVED) {
            if (count(shift, field) != count(review, field)) throw DocValidationException.of("pos.review.sales-arrived", "field", "shift", "shift", name);
        }
        review.set("reviewer", caller.userId() == null ? review.owner() : caller.userId());
        review.set("reviewed_at", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(clock.now().truncatedTo(ChronoUnit.SECONDS)));
        docs.updateSystemFields(Pos.SHIFT, name, shift.version(), Map.of("needs_review", false)).orElseThrow();   // this has it alone
    }

    @Override
    public void onCancel(Document review) { throw DocValidationException.of("pos.review.no-cancel"); }

    private static void requireMarked(Document shift) {
        if (shift.docstatus() != 1 || !Pos.yes(shift.get("needs_review"))) throw DocValidationException.of("pos.review.not-needed", "field", "shift", "shift", shift.name());
    }

    private static int count(Document doc, String field) {
        BigDecimal n = Pos.number(doc.get(field));
        return n == null ? 0 : n.intValueExact();
    }
}
