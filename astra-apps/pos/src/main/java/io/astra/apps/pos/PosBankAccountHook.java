package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Where the money of VietQR payments goes. Whoever changes this can take the customers' money, so every state it was
 * ever in stays on the document with who saved it and when, and nothing can be taken off that list.
 */
@ApplicationScoped
public class PosBankAccountHook implements DocLifecycleHook {

    static final String DOCTYPE = "PosBankAccount";

    private static final String EVERY_STORE = "all-stores";
    private static final String ONE_STORE = "store-";   // no store can be mistaken for all of them

    private static final Pattern BIN = Pattern.compile("[0-9]{6}");
    /** What a VietQR code can carry. */
    private static final Pattern ACCOUNT = Pattern.compile("[A-Za-z0-9]{1,19}");
    private static final List<String> WATCHED = List.of("bank_bin", "account_number", "holder", "active");

    @Inject DocumentService docs;
    @Inject Caller caller;
    @Inject BusinessClock clock;

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void beforeSave(Document account) {
        List<Message> errors = new ArrayList<>();
        String id = Pos.blank(account.get("store")) ? EVERY_STORE : ONE_STORE + account.getString("store");
        if (account.name() != null && !account.name().equals(id)) errors.add(Message.of("pos.bank.store-fixed", "field", "store"));
        for (String field : List.of("bank_bin", "account_number", "holder")) {
            if (account.get(field) instanceof String text) account.set(field, text.strip());
            if (Pos.blank(account.get(field))) errors.add(Message.of("doctype.field.required", "field", field));
        }
        refuseUnless(BIN, account, "bank_bin", "pos.bank.bin-invalid", errors);
        refuseUnless(ACCOUNT, account, "account_number", "pos.bank.account-invalid", errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        account.set("account_id", id);
        remember(account);
    }

    private static void refuseUnless(Pattern pattern, Document account, String field, String code, List<Message> errors) {
        if (!Pos.blank(account.get(field)) && !pattern.matcher(account.getString(field)).matches()) errors.add(Message.of(code, "field", field));
    }

    /** Adds a row to the changes when something differs from the last one. */
    private void remember(Document account) {
        List<Map<String, Object>> changes = new ArrayList<>();
        for (Document.Row row : account.rows("changes")) changes.add(new LinkedHashMap<>(row.data()));
        Map<String, Object> last = changes.isEmpty() ? Map.of() : changes.getLast();
        if (!changes.isEmpty() && WATCHED.stream().allMatch(f -> Objects.equals(text(last.get(f)), text(account.get(f))))) return;
        Map<String, Object> change = new LinkedHashMap<>();
        for (String field : WATCHED) change.put(field, account.get(field));
        change.put("changed_by", caller.userId() == null ? account.owner() : caller.userId());
        change.put("changed_at", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(clock.now().truncatedTo(ChronoUnit.SECONDS)));
        changes.add(change);
        // A full list would have to lose its oldest rows, and then a hundred small changes would hide a large one.
        if (changes.size() > Pos.MAX_ROWS) throw DocValidationException.of("pos.bank.too-many-changes", "max", Pos.MAX_ROWS);
        account.set("changes", changes);
    }

    private static String text(Object value) { return value == null ? "" : value.toString(); }
}
