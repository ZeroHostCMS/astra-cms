package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Opens a shift: creating the document does it, and a register has at most one open shift.
 *
 * <p>A closed shift is a submitted one, and a submitted document is final. Closing has to count the cash and post the
 * shift to the general ledger. Nothing does that yet, so submitting is refused: a shift closed without its accounting
 * could never be given it afterwards.
 */
@ApplicationScoped
public class PosShiftHook implements DocLifecycleHook {

    /** More than one till can ring up: a receipt every nine seconds, day and night. */
    private static final int MOST_RECEIPTS_A_DAY = 10_000;

    @Inject DocumentService docs;
    @Inject BusinessClock clock;

    @Override
    public String doctype() { return Pos.SHIFT; }

    @Override
    public void beforeSave(Document shift) {
        List<Message> errors = new ArrayList<>();
        if (Pos.blank(shift.get("register"))) errors.add(Message.of("doctype.field.required", "field", "register"));
        if (Pos.blank(shift.get("opening_cash"))) errors.add(Message.of("doctype.field.required", "field", "opening_cash"));
        else if (Pos.number(shift.get("opening_cash")).signum() < 0) errors.add(Message.of("pos.shift.opening-cash-negative", "field", "opening_cash"));
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        if (shift.name() == null) open(shift);
        else requireSameRegister(shift);
    }

    @Override
    public void onSubmit(Document shift) { throw DocValidationException.of("pos.shift.closing-unavailable"); }

    @Override
    public void onCancel(Document shift) { throw DocValidationException.of("pos.shift.no-cancel"); }

    private void open(Document shift) {
        String name = shift.getString("register");
        docs.lock(Pos.REGISTER, name, LockMode.EXCLUSIVE);   // of two shifts opened at once, the second one sees the first
        Document register = docs.get(Pos.REGISTER, name).orElseThrow();
        List<Message> errors = new ArrayList<>();
        if (!Pos.active(register.get("active"))) errors.add(Message.of("pos.shift.register-inactive", "field", "register", "register", name));
        // One device counts the receipts of a register, or two receipts could get one number.
        if (Pos.blank(register.get("device")) || !register.getString("device").equals(shift.getString("device"))) {
            errors.add(Message.of("pos.shift.device-other", "field", "device", "register", name));
        }
        PosRegisterHook.checkPlace(docs, register, "register", "register", errors);
        // Without it, no sale of the shift could be posted to stock. Nobody can delete it once it is there.
        if (docs.get(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME).isEmpty()) errors.add(Message.of("pos.shift.accounts-missing"));
        if (!docs.find(Pos.SHIFT, Map.of("register", name, "docstatus", "0"), 1).isEmpty()) {
            errors.add(Message.of("pos.shift.already-open", "field", "register", "register", name));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        for (String field : List.of("store", "warehouse")) shift.set(field, register.getString(field));
        for (String field : List.of("takes_cash", "takes_vietqr")) shift.set(field, Pos.yes(register.get(field)));
        shift.set("cashier", shift.owner());
        shift.set("business_date", clock.today().toString());
        shift.set("first_counter", firstCounter(name, clock.today()));
        shift.set("opened_at", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(clock.now().truncatedTo(ChronoUnit.SECONDS)));
    }

    /**
     * One above the highest counter submitted for the register on that day, so that a device that was wiped or replaced does
     * not give out numbers again. A draft has no claim to its number: it gets that when it is submitted, if the number is
     * still free, and one left over from a closed shift never can be. The caller has the register alone and found no open shift. Every earlier shift is
     * therefore closed, and no sale can still arrive for it.
     */
    private int firstCounter(String register, LocalDate day) {
        String start = ReceiptNumber.start(register, day);
        int highest = docs.find(Pos.SALE, Map.of("register", register, "business_date", day.toString(), "docstatus", "1"), MOST_RECEIPTS_A_DAY).stream()
                .mapToInt(s -> ReceiptNumber.counter(s.getString("receipt_number"), start).orElse(0)).max().orElse(0);
        return highest + 1;
    }

    /** What was copied from the register belongs to it; another register means another shift. */
    private void requireSameRegister(Document shift) {
        Document stored = docs.get(Pos.SHIFT, shift.name()).orElseThrow();
        List<Message> errors = new ArrayList<>();
        for (String field : List.of("register", "device")) {
            if (!Objects.equals(stored.getString(field), shift.getString(field))) errors.add(Message.of("pos.shift.opening-fixed", "field", field));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }
}
