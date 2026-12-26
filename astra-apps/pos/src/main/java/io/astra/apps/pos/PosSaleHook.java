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
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Takes in receipts. A sale has already happened when it arrives: the customer has paid and left. So it is refused only
 * when it is malformed, and whatever else is wrong with it (its prices, its promotion, the stock) is written down for
 * the manager instead.
 *
 * <p><b>Order of locks.</b> InventoryAccounts shared; the turn at the shift and then the shift, shared for a receipt and exclusively to close it or for a
 * late sale; for a late sale the register; the receipt itself, and for a return the original sale; the stock ledger; the
 * receipt number, which the name of PosSaleCost claims; and for a late sale or a closing the general ledger. Documents
 * that move stock take the accounts and then the two ledgers, and so fit in. Whoever opens a shift holds the register and
 * waits for none of the others. Whoever counts takes the turn and the shift alone and nothing else. Before it has its locks, a sale holds nothing that any of them waits for:
 * only its idempotency key and its own new row, which a repeat of the same sale waits for with empty hands.
 */
@ApplicationScoped
public class PosSaleHook implements DocLifecycleHook {

    static final String RETURN = "Return";

    private static final Duration CLOCKS_MAY_DIFFER = Duration.ofMinutes(10);

    @Inject DocumentService docs;
    @Inject Caller caller;
    @Inject BusinessClock clock;
    @Inject PriceCheck prices;
    @Inject Returns returns;
    @Inject SaleStock stock;
    @Inject ShiftPosting posting;

    @Override
    public String doctype() { return Pos.SALE; }

    @Override
    public void beforeSave(Document sale) {
        // Whose receipt it is was decided by its kind when it was created.
        if (sale.name() != null && !Objects.equals(sale.getString("kind"), docs.get(Pos.SALE, sale.name()).orElseThrow().getString("kind"))) {
            throw DocValidationException.of("pos.sale.kind-fixed", "field", "kind");
        }
        Document shift = openShift(sale);
        // A sale is its cashier's, whoever sends it: they find it among their own, and a repeat from their device gets its answer.
        if (sale.name() == null && !isReturn(sale)) sale.owner(shift.owner());
        SaleForm.check(sale, shift, seenBy(sale, shift));
        if (isReturn(sale)) returns.fill(sale, false);
        stamp(sale, shift);
    }

    @Override
    public void onSubmit(Document sale) {
        docs.lock(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME, LockMode.SHARED);
        boolean late = Pos.yes(sale.get("late"));   // set when it was saved, and a closed shift never opens again
        if (!Pos.blank(sale.get("shift"))) {
            // From here until the sale is committed the shift cannot be closed: a sale is in the totals or refused, never
            // missed. A late sale is counted on the shift, so it needs it alone.
            LockMode mode = late ? LockMode.EXCLUSIVE : LockMode.SHARED;
            docs.takeTurn(Pos.SHIFT, sale.getString("shift"), mode);   // or sales without a pause would keep a count or a closing waiting
            docs.lock(Pos.SHIFT, sale.getString("shift"), mode);
        }
        // Late sales of two shifts of one register and day can have one number, and must not claim the same new one.
        if (late) docs.lock(Pos.REGISTER, sale.getString("register"), LockMode.EXCLUSIVE);
        requireStillDraft(sale);
        Document shift = openShift(sale);
        SaleForm.check(sale, shift, seenBy(sale, shift));
        nameSubmitter(sale, shift);
        if (isReturn(sale)) {
            Returns.Filled filled = returns.fill(sale, true);
            SaleForm.requirePaid(sale);
            stamp(sale, shift);
            stock.bringBack(sale, shift, filled);
        } else {
            SaleForm.requirePaid(sale);
            stamp(sale, shift);
            Optional<PriceBook> book = prices.book(sale.getString("price_book"));
            prices.check(sale, shift, book);
            if (late) {
                sale.set("receipt_number", lateNumber(sale.getString("receipt_number")));
                posting.late(sale, shift, stock.take(sale, shift, book, clock.today()));
            } else {
                stock.take(sale, shift, book, LocalDate.parse(shift.getString("business_date")));
            }
        }
    }

    private String lateNumber(String printed) {
        int attempt = 1;
        while (docs.get(Pos.COST, ReceiptNumber.late(printed, attempt)).isPresent()) attempt++;
        return ReceiptNumber.late(printed, attempt);
    }

    /** Of two submits of one draft at once the second waits here for the first, and finds the receipt submitted. */
    private void requireStillDraft(Document sale) {
        docs.lock(Pos.SALE, sale.name(), LockMode.EXCLUSIVE);
        if (docs.get(Pos.SALE, sale.name()).orElseThrow().docstatus() != 0) throw DocValidationException.of("pos.sale.already-submitted");
    }

    /** The goods and the money have changed hands; only another receipt can say that they went back. */
    @Override
    public void onCancel(Document sale) { throw DocValidationException.of("pos.sale.no-cancel"); }

    static boolean isReturn(Document sale) { return RETURN.equals(sale.getString("kind")); }

    /** Who is doing this: the caller, or outside a request whoever the document belongs to. */
    private String user(Document sale) { return caller.userId() == null ? sale.owner() : caller.userId(); }

    /** Who saw a transfer: the cashier who sold, though a manager sends the sale later; and whoever gives money back. */
    private String seenBy(Document sale, Document shift) { return isReturn(sale) ? user(sale) : shift.owner(); }

    /** Whether a manager sends what a cashier sold. Outside a request nobody is there to be named, so then it is refused. */
    private boolean sendsForAnother() { return caller.userId() != null && Pos.manages(caller); }

    /**
     * The shift, which must be open. A cashier sells only in a shift they opened, and is not told whether another one
     * exists. A manager can send the sales of a cashier who does not come back, and the sale then names both. A return is
     * made by a manager in whatever shift is open at the till, because its cash drawer pays for it.
     * Only a sale that says it is late may name a shift that was closed.
     */
    private Document openShift(Document sale) {
        if (isReturn(sale) && !Pos.manages(caller)) {
            throw new LocalizedException(403, Message.of("pos.return.not-allowed"));
        }
        if (Pos.blank(sale.get("shift"))) throw DocValidationException.of("doctype.field.required", "field", "shift");
        String name = sale.getString("shift");
        Document shift = docs.get(Pos.SHIFT, name).filter(s -> isReturn(sale) || Objects.equals(s.owner(), user(sale)) || sendsForAnother())
                .orElseThrow(() -> DocValidationException.of("pos.sale.not-your-shift", "field", "shift", "shift", name));
        if (shift.docstatus() != 0 && (isReturn(sale) || !Pos.yes(sale.get("late")))) throw DocValidationException.of("pos.shift.closed", "field", "shift", "shift", name);
        return shift;
    }

    /** Names who submits, unless they wrote it. Comes before {@link #stamp}, which takes a submitter for the sender if there is none. */
    private void nameSubmitter(Document sale, Document shift) {
        String writer = Pos.blank(sale.get("sent_by")) ? shift.owner() : sale.getString("sent_by");
        if (caller.userId() != null && !caller.userId().equals(writer)) sale.set("submitted_by", caller.userId());
    }

    /** What the server knows better than the device: where and on which business day it was sold, and when it arrived. */
    private void stamp(Document sale, Document shift) {
        for (String field : List.of("cashier", "register", "store", "business_date")) sale.set(field, shift.getString(field));
        // The first one stays: whoever submits what somebody else wrote does not make it their own.
        if (Pos.blank(sale.get("sent_by")) && caller.userId() != null && !caller.userId().equals(shift.owner())) sale.set("sent_by", caller.userId());
        if (Pos.blank(sale.get("received_at"))) {
            ZonedDateTime now = clock.now().truncatedTo(ChronoUnit.SECONDS);
            sale.set("received_at", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(now));
        }
        sale.set("printed_number", sale.getString("receipt_number"));   // before a late sale is given another one
        sale.set("late", shift.docstatus() != 0);   // said of an open shift it means nothing
        sale.set("after_closing", shift.docstatus() != 0 && madeAfter(sale, OffsetDateTime.parse(shift.getString("closed_at"))));
        sale.set("time_differs", timeDoesNotFit(sale, shift));
    }

    /** Whether the sale was made after {@code closed}, by more than clocks may differ. Its time is already less {@code clock_offset}. */
    private static boolean madeAfter(Document sale, OffsetDateTime closed) {
        return OffsetDateTime.parse(sale.getString("device_time")).isAfter(closed.plus(CLOCKS_MAY_DIFFER));
    }

    /**
     * Whether the time of the sale has to be looked at. Nothing is sold before the shift is opened, which takes a connection,
     * so the device knew the server's time by then. Promotions and prices are those of {@code device_time}: an earlier one
     * could claim an offer that was over.
     */
    private static boolean timeDoesNotFit(Document sale, Document shift) {
        return clockIsWrong(sale)
                || OffsetDateTime.parse(sale.getString("device_time")).isBefore(OffsetDateTime.parse(shift.getString("opened_at")).minus(CLOCKS_MAY_DIFFER));
    }

    /**
     * The device says how far off its clock was when it last reached the server; the time of the sale is then right, and
     * its clock still needs to be set. A sale that only arrives late, because the shop had no internet, says nothing about
     * the clock; one that arrives before it was made does.
     */
    private static boolean clockIsWrong(Document sale) {
        BigDecimal offset = Pos.number(sale.get("clock_offset"));
        if (offset != null && offset.abs().compareTo(BigDecimal.valueOf(CLOCKS_MAY_DIFFER.toSeconds())) > 0) return true;
        OffsetDateTime received = OffsetDateTime.parse(sale.getString("received_at"));
        return OffsetDateTime.parse(sale.getString("device_time")).isAfter(received.plus(CLOCKS_MAY_DIFFER));
    }
}
