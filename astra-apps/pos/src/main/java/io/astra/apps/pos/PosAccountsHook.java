package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The accounts that sales are posted to. None of them may hold the value of stock, because nothing but stock may move
 * such an account; {@link InventoryAccountsRuleHook} keeps the same rule from the other side.
 */
@ApplicationScoped
public class PosAccountsHook implements DocLifecycleHook {

    static final String DOCTYPE = "PosAccounts";

    /** The name of the only document of its kind. */
    static final String NAME = "pos-accounts";

    /** Every account field, and the types of account it takes. */
    static final Map<String, Set<String>> TYPES = new LinkedHashMap<>();
    static {
        TYPES.put("cash", Set.of("Asset"));
        TYPES.put("bank", Set.of("Asset"));
        TYPES.put("revenue", Set.of("Income"));
        TYPES.put("vat_payable", Set.of("Liability"));
        TYPES.put("cash_shortage", Set.of("Asset", "Expense"));   // to be cleared up, or lost
        TYPES.put("cash_surplus", Set.of("Liability", "Income"));
    }

    @Inject DocumentService docs;

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void beforeSave(Document settings) {
        settings.set("settings_id", NAME);
        List<Message> errors = new ArrayList<>();
        for (String field : TYPES.keySet()) {
            if (Pos.blank(settings.get(field))) errors.add(Message.of("doctype.field.required", "field", field));
        }
        checkLimit(settings.get("difference_limit"), "difference_limit", errors);
        Set<String> stores = new HashSet<>();
        int i = 0;
        for (Document.Row row : settings.rows("stores")) {
            String at = "stores[" + i++ + "].";
            if (!stores.add(row.getString("store"))) errors.add(Message.of("pos.accounts.store-repeated", "field", at + "store", "store", row.getString("store")));
            checkLimit(row.get("difference_limit"), at + "difference_limit", errors);
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);

        // Held until this is saved: whoever names an inventory account meanwhile waits, and then finds these accounts.
        // Without the document there would be nothing to hold, so it comes first.
        if (docs.get(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME).isEmpty()) throw DocValidationException.of("pos.shift.accounts-missing");
        docs.lock(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME, LockMode.SHARED);
        Set<String> inventory = inventoryAccounts(docs.get(Pos.ACCOUNTS, Pos.ACCOUNTS_NAME).orElseThrow());
        Map<String, Document> accounts = docs.getAll("Account", TYPES.keySet().stream().map(settings::getString).toList());
        TYPES.forEach((field, types) -> {
            String name = settings.getString(field);
            Document account = accounts.get(name);   // the kernel reports a Link that leads nowhere
            if (account != null && !types.contains(account.getString("root_type"))) {
                errors.add(Message.of("pos.accounts.type-wrong", "field", field, "account", name, "type", account.getString("root_type")));
            }
            if (inventory.contains(name)) errors.add(Message.of("pos.accounts.holds-stock", "field", field, "account", name));
        });
        String shortage = settings.getString("cash_shortage");
        if (shortage.equals(settings.getString("cash")) || shortage.equals(settings.getString("bank"))) {
            errors.add(Message.of("pos.accounts.shortage-is-money", "field", "cash_shortage", "account", shortage));   // it would vanish in there
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    private static void checkLimit(Object limit, String field, List<Message> errors) {
        if (Pos.blank(limit)) errors.add(Message.of("doctype.field.required", "field", field));
        else if (Pos.number(limit).signum() < 0) errors.add(Message.of("pos.accounts.limit-negative", "field", field));
    }

    /** Every account that InventoryAccounts lets hold the value of stock. */
    static Set<String> inventoryAccounts(Document accounts) {
        Set<String> out = new HashSet<>();
        if (!Pos.blank(accounts.get("inventory_account"))) out.add(accounts.getString("inventory_account"));
        for (Document.Row row : accounts.rows("warehouses")) out.add(row.getString("inventory_account"));
        return out;
    }
}
