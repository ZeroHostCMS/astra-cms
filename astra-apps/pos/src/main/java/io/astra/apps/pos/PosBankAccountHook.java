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
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Where the money of VietQR payments goes. Whoever changes this can take the customers' money, so every state it was
 * ever in is kept beside it as a {@link PosBankAccountChangeHook PosBankAccountChange}, with who saved it and when.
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
        Pos.requirePerson(caller, "pos.bank.agent-changes");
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

    /** Writes down what the account becomes, when that differs from what is stored. */
    private void remember(Document account) {
        Optional<Document> stored = account.name() == null ? Optional.empty() : docs.get(DOCTYPE, account.name());
        if (stored.filter(s -> WATCHED.stream().allMatch(f -> Objects.equals(text(s.get(f)), text(account.get(f))))).isPresent()) return;
        String user = caller.userId() == null ? account.owner() : caller.userId();
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("account", account.getString("account_id"));
        for (String field : WATCHED) change.put(field, account.get(field));
        change.put("changed_by", user);
        change.put("changed_at", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(clock.now().truncatedTo(ChronoUnit.SECONDS)));
        PosBankAccountChangeHook.record(docs, change, user);
    }

    private static String text(Object value) { return value == null ? "" : value.toString(); }
}
