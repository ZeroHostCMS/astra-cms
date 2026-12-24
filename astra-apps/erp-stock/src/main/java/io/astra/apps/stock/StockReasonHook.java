package io.astra.apps.stock;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A reason stands for an account, so that no one who enters stock has to choose one. Goods received are paid from an
 * asset, owed, or put in by the owner; they are no income, and no expense until they are used. Goods issued are an
 * expense, or taken out by the owner; giving them away against cash would be a sale.
 */
@ApplicationScoped
public class StockReasonHook implements DocLifecycleHook {

    static final String DOCTYPE = "StockReason";

    private static final Set<String> RECEIPT_TYPES = Set.of("Asset", "Liability", "Equity");
    private static final Set<String> ISSUE_TYPES = Set.of("Expense", "Equity");

    @Inject DocumentService docs;
    @Inject StockDocuments documents;

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void beforeSave(Document reason) {
        List<Message> errors = new ArrayList<>();
        if (reason.name() != null && !reason.name().equals(reason.getString("title"))) {
            errors.add(Message.of("stock.reason.title-fixed", "field", "title", "current", reason.name()));   // documents link to it
        }
        String purpose = reason.getString("purpose");
        // An overlay may add an option, but no document would know what to do with it.
        if (!"Receipt".equals(purpose) && !"Issue".equals(purpose)) errors.add(Message.of("stock.reason.purpose-unknown", "field", "purpose", "value", purpose));
        String account = reason.getString("account");
        if (StockDocuments.blank(account)) {
            errors.add(Message.of("doctype.field.required", "field", "account"));
        } else {
            docs.get("Account", account).map(a -> a.getString("root_type")).ifPresent(type -> {   // the kernel reports a Link that leads nowhere
                if ("Receipt".equals(purpose) && !RECEIPT_TYPES.contains(type)) errors.add(Message.of("stock.reason.receipt-account", "field", "account", "account", account));
                if ("Issue".equals(purpose) && !ISSUE_TYPES.contains(type)) errors.add(Message.of("stock.reason.issue-account", "field", "account", "account", account));
            });
            // Held until this is saved: whoever makes the account an inventory account meanwhile waits, and then finds this reason.
            if (documents.accountsIfSet().filter(a -> a.holdsStock(account)).isPresent()) {
                errors.add(Message.of("stock.accounts.inventory-elsewhere", "field", "account", "account", account));
            }
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }
}
