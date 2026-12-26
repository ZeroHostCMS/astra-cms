package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;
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
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Opens a shift: creating the document does it, and a register has at most one open shift.
 *
 * <p>A closed shift is a submitted one, and a submitted document is final. The cashier first saves what is in the drawer,
 * without being told what should be there, and then submits: only that compares the two and posts the shift to the
 * general ledger. A difference above the limit takes a manager.
 */
@ApplicationScoped
public class PosShiftHook implements DocLifecycleHook {

    /** All that a cashier may write on a shift once it is open. */
    private static final String COUNT = "counted_cash";

    /** The register as long as the shift is open. Asked with register and docstatus, every shift the register ever had is read to find none open. */
    private static final String OPEN_REGISTER = "open_register";

    /** One count and one correction. With more, a cashier could find out by trying which difference is accepted. */
    private static final int MOST_COUNTS = 2;

    @Inject DocumentService docs;
    @Inject BusinessClock clock;
    @Inject Caller caller;
    @Inject ShiftPosting posting;
    @Inject PriceBookContent menu;

    @Override
    public String doctype() { return Pos.SHIFT; }

    @Override
    public void beforeSave(Document shift) {
        List<Message> errors = new ArrayList<>();
        if (Pos.blank(shift.get("register"))) errors.add(Message.of("doctype.field.required", "field", "register"));
        if (Pos.blank(shift.get("opening_cash"))) errors.add(Message.of("doctype.field.required", "field", "opening_cash"));
        else if (Pos.number(shift.get("opening_cash")).signum() < 0) errors.add(Message.of("pos.shift.opening-cash-negative", "field", "opening_cash"));
        if (!Pos.blank(shift.get("counted_cash")) && Pos.number(shift.get("counted_cash")).signum() < 0) {
            errors.add(Message.of("pos.shift.count-negative", "field", "counted_cash"));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        if (shift.name() == null) open(shift);
        else change(shift);
    }

    /**
     * Closes the shift. Sales hold it shared until they are committed, so once this has it alone every sale is either in the
     * totals or refused. The accounts come first, as in every document that posts.
     */
    @Override
    public void onSubmit(Document shift) {
        boolean manager = Pos.manages(caller);
        if (!manager && !Objects.equals(shift.owner(), caller.userId())) throw new LocalizedException(403, Message.of("pos.shift.not-yours"));
        docs.lock(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME, LockMode.SHARED);
        docs.takeTurn(Pos.SHIFT, shift.name(), LockMode.EXCLUSIVE);
        docs.lock(Pos.SHIFT, shift.name(), LockMode.EXCLUSIVE);
        if (docs.get(Pos.SHIFT, shift.name()).orElseThrow().docstatus() != 0) throw DocValidationException.of("pos.shift.closed", "field", "docstatus", "shift", shift.name());
        if (Pos.blank(shift.get("counted_cash"))) throw DocValidationException.of("pos.shift.not-counted", "field", "counted_cash");
        posting.close(shift, manager);
        shift.set("closed_by", caller.userId() == null ? shift.owner() : caller.userId());
        shift.set("closed_at", now());
        shift.set(OPEN_REGISTER, null);
    }

    @Override
    public void onCancel(Document shift) { throw DocValidationException.of("pos.shift.no-cancel"); }

    private void open(Document shift) {
        String name = shift.getString("register");
        docs.lock(Pos.REGISTER, name, LockMode.EXCLUSIVE);   // of two shifts opened at once, the second one sees the first
        Document register = docs.get(Pos.REGISTER, name).orElseThrow();
        List<Message> errors = new ArrayList<>();
        if (!Pos.active(register.get("active"))) errors.add(Message.of("pos.shift.register-inactive", "field", "register", "register", name));
        // One device counts the receipts of a register, or two receipts could get one number.
        Pos.checkLength("device", shift.get("device"), DeviceCode.MOST_TEXT, errors);
        if (!DeviceCode.matches(register.getString("device"), shift.getString("device"))) {
            errors.add(Message.of("pos.shift.device-other", "field", "device", "register", name));
        }
        PosRegisterHook.checkPlace(docs, register, "register", "register", errors);
        // Without it, no sale of the shift could be posted to stock. Nobody can delete it once it is there.
        if (docs.get(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME).isEmpty()) errors.add(Message.of("pos.shift.accounts-missing"));
        // Nor could it be closed without these, and that must not come out at the end of the day.
        if (docs.get(PosAccountsHook.DOCTYPE, PosAccountsHook.NAME).isEmpty()) errors.add(Message.of("pos.shift.pos-accounts-missing"));
        if (!Pos.blank(shift.get("counted_cash"))) errors.add(Message.of("pos.shift.count-too-early", "field", "counted_cash"));
        if (!docs.find(Pos.SHIFT, Map.of(OPEN_REGISTER, name), 1).isEmpty()) {
            errors.add(Message.of("pos.shift.already-open", "field", "register", "register", name));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        // A register that was bound before fingerprints still shows the code: its hook replaces it.
        if (!DeviceCode.isFingerprint(register.getString("device"))) docs.update(Pos.REGISTER, name, Map.of("device", shift.getString("device"))).orElseThrow();
        shift.set("device", DeviceCode.fingerprint(shift.getString("device")));
        shift.set("price_book", currentBook());
        for (String field : List.of("store", "warehouse")) shift.set(field, register.getString(field));
        for (String field : List.of("takes_cash", "takes_vietqr")) shift.set(field, Pos.yes(register.get(field)));
        shift.set(OPEN_REGISTER, name);
        shift.set("cashier", shift.owner());
        shift.set("business_date", clock.today().toString());
        shift.set("first_counter", firstCounter(name, clock.today()));
        shift.set("opened_at", now());
    }

    /** Which prices are right from now on, so that a sale with older ones is noticed. Without a menu there is none, and a shift opens all the same. */
    private String currentBook() {
        try {
            return menu.version();
        } catch (DocValidationException noBook) {
            return null;
        }
    }

    private String now() { return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(clock.now().truncatedTo(ChronoUnit.SECONDS)); }

    /**
     * One above the highest counter submitted for the register on that day, so that a device that was wiped or replaced does
     * not give out numbers again. A draft has no claim to its number: it gets that when it is submitted, if the number is
     * still free. The caller has the register alone and found no open shift. Every earlier shift is therefore closed, and a
     * sale that still arrives for one is kept under another number. Those that did arrive count here all the same, so that
     * no number is printed twice without need.
     *
     * <p>Asked by way of the shifts of the day, whose sales have its register and date. Given both of those at once,
     * PostgreSQL may take the index of the register and read all it ever sold.
     */
    private int firstCounter(String register, LocalDate day) {
        String start = ReceiptNumber.start(register, day);
        Selection today = new Selection(Pos.SHIFT, Map.of("business_date", day.toString()), List.of("register"), Pos.MOST_RECEIPTS);
        List<Selection> receipts = docs.findTogether(List.of(today)).getFirst().stream().filter(s -> register.equals(s.getString("register")))
                .map(s -> new Selection(Pos.SALE, Map.of("shift", s.name(), "docstatus", "1"), List.of("receipt_number"), Pos.MOST_RECEIPTS)).toList();
        int highest = docs.findTogether(receipts).stream().flatMap(List::stream)
                .mapToInt(s -> ReceiptNumber.counter(ReceiptNumber.printed(s.getString("receipt_number")), start).orElse(0)).max().orElse(0);
        return highest + 1;
    }

    /**
     * A manager may correct what was typed in, but not the register: what was copied from it belongs to it. A cashier
     * counts the cash and nothing else, and at most {@link #MOST_COUNTS} times. The first count stays beside a corrected one.
     * Of two counts saved at one moment the kernel refuses the second, because the shift has changed since it was read.
     *
     * <p>A count holds for the receipts there were, and {@link ShiftPosting#close} refuses it once there are more: otherwise a
     * cashier could move the difference with small sales until it is accepted. The same amount saved again is therefore a new
     * count when receipts were added, and else the same one. A receipt that is being saved meanwhile is not seen here, so it
     * can only make a good count invalid, never a stale one valid.
     *
     * <p>The same amount from another person is a count of theirs. This sees the shift as it would be stored and not what
     * was sent, so whoever saves it without any change, after a receipt or after somebody else counted, has counted too.
     */
    private void change(Document shift) {
        Document stored = docs.get(Pos.SHIFT, shift.name()).orElseThrow();
        List<Message> errors = new ArrayList<>();
        for (String field : List.of("register", "device")) {
            if (!Objects.equals(stored.getString(field), shift.getString(field))) errors.add(Message.of("pos.shift.opening-fixed", "field", field));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        boolean manager = Pos.manages(caller);
        Optional<String> other = changedBesidesCount(stored, shift);
        if (!manager && other.isPresent()) throw new LocalizedException(403, Message.of("pos.shift.only-count", "field", other.get()));
        // Read before waiting: whoever counted has not seen the cash of a sale that is still being saved, and has to count again.
        int receipts = posting.receipts(shift.name());
        docs.takeTurn(Pos.SHIFT, shift.name(), LockMode.EXCLUSIVE);   // or sales without a pause would keep this waiting
        docs.lock(Pos.SHIFT, shift.name(), LockMode.EXCLUSIVE);
        boolean sameAmount = same(stored.get(COUNT), shift.get(COUNT));
        // Whoever corrects another field has not counted, though the amount is among what is saved.
        String user = caller.userId() == null ? shift.owner() : caller.userId();
        boolean countedAgain = sameAmount && other.isEmpty() && (!same(stored.get("counted_receipts"), receipts) || !same(stored.get("counted_by"), user));
        if (!Pos.blank(shift.get(COUNT)) && (!sameAmount || countedAgain)) {
            int counts = Pos.blank(stored.get("counts")) ? 0 : Pos.number(stored.get("counts")).intValueExact();
            if (!manager && counts >= MOST_COUNTS) throw DocValidationException.of("pos.shift.counted-too-often", "field", COUNT, "max", MOST_COUNTS);
            shift.set("counts", counts + 1);
            shift.set("counted_receipts", receipts);
            shift.set("counted_by", user);
            if (Pos.blank(stored.get("first_count"))) {
                shift.set("first_count", shift.get(COUNT));
                shift.set("first_counted_by", user);
            }
        }
    }

    /** A field other than the count that differs from what is stored. */
    private static Optional<String> changedBesidesCount(Document stored, Document shift) {
        Set<String> fields = new TreeSet<>(stored.data().keySet());
        fields.addAll(shift.data().keySet());   // also one that an overlay added
        fields.remove(COUNT);
        return fields.stream().filter(field -> !same(stored.get(field), shift.get(field))).findFirst();
    }

    private static boolean same(Object before, Object now) {
        if (Pos.blank(before) || Pos.blank(now)) return Pos.blank(before) && Pos.blank(now);
        if (before instanceof Number && now instanceof Number) return Pos.number(before).compareTo(Pos.number(now)) == 0;
        return before.toString().equals(now.toString());
    }
}
