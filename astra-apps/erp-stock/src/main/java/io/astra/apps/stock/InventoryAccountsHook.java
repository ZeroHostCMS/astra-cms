package io.astra.apps.stock;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import io.astra.spi.ledger.GeneralLedger;
import io.astra.spi.stock.StockLedger;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * An inventory account equals the value of the stock in its warehouses. That holds only when it starts at zero, while
 * nothing else posts to it, and while a warehouse keeps its account as long as it holds stock.
 */
@ApplicationScoped
public class InventoryAccountsHook implements DocLifecycleHook {

    /** Every field that must not name an inventory account. */
    private static final List<String> OTHERS = List.of("cost_of_goods_sold", "receipt_counterpart", "issue_expense", "count_shortage", "count_surplus");

    @Inject DocumentService docs;
    @Inject StockLedger stock;
    @Inject GeneralLedger ledger;

    @Override
    public String doctype() { return InventoryAccounts.DOCTYPE; }

    @Override
    public void beforeSave(Document settings) {
        settings.set("settings_id", InventoryAccounts.NAME);   // one name for all, so there is only one: see Company
        List<Message> errors = new ArrayList<>();
        // Postings need every account, also when an overlay dropped the requirement.
        for (String field : Stream.concat(Stream.of("inventory_account"), OTHERS.stream()).toList()) {
            if (StockDocuments.blank(settings.get(field))) errors.add(Message.of("doctype.field.required", "field", field));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        Map<String, String> inventory = new LinkedHashMap<>();   // field → account
        inventory.put("inventory_account", settings.getString("inventory_account"));
        Set<String> warehouses = new HashSet<>();
        int i = 0;
        for (Document.Row row : settings.rows("warehouses")) {
            String at = "warehouses[" + i++ + "].";
            if (!warehouses.add(row.getString("warehouse"))) {
                errors.add(Message.of("stock.accounts.warehouse-repeated", "field", at + "warehouse", "warehouse", row.getString("warehouse")));
            }
            inventory.put(at + "inventory_account", row.getString("inventory_account"));
        }
        for (String field : OTHERS) {
            if (inventory.containsValue(settings.getString(field))) {
                errors.add(Message.of("stock.accounts.inventory-elsewhere", "field", field, "account", settings.getString(field)));
            }
        }
        Map<String, Document> accounts = docs.getAll("Account", inventory.values());
        inventory.forEach((field, name) -> {
            Document account = accounts.get(name);   // the kernel reports a Link that leads nowhere
            if (account != null && !"Asset".equals(account.getString("root_type"))) {
                errors.add(Message.of("stock.accounts.not-an-asset", "field", field, "account", name));
            }
        });
        if (errors.isEmpty()) checkLedgers(settings, inventory, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /**
     * Compares with what is posted. Documents that move stock hold the settings shared until they commit, so once this has
     * them alone, every balance they make is final and no new one can start.
     *
     * @param inventory field → inventory account
     */
    private void checkLedgers(Document settings, Map<String, String> inventory, List<Message> errors) {
        InventoryAccounts next = InventoryAccounts.of(settings);
        InventoryAccounts before = null;   // there are none yet
        if (settings.name() != null) {
            InventoryAccounts stored = stored();
            if (stored.inventory().equals(next.inventory()) && stored.byWarehouse().equals(next.byWarehouse())) return;   // hold up nobody
            docs.lock(InventoryAccounts.DOCTYPE, InventoryAccounts.NAME, LockMode.EXCLUSIVE);
            before = stored();   // again: if somebody changed the settings meanwhile, saving this older version fails, whatever is found here
        }
        checkAdopted(before, inventory, errors);
        if (before != null) checkStock(before, next, errors);
    }

    private InventoryAccounts stored() {
        return docs.get(InventoryAccounts.DOCTYPE, InventoryAccounts.NAME).map(InventoryAccounts::of).orElseThrow();
    }

    /** What an account holds when it becomes an inventory account is no stock, and what a reason would post to it is none either. */
    private void checkAdopted(InventoryAccounts before, Map<String, String> inventory, List<Message> errors) {
        Set<String> seen = new HashSet<>();
        inventory.forEach((field, account) -> {
            if (before != null && before.holdsStock(account) || !seen.add(account)) return;
            BigDecimal balance = ledger.balance(account, null);
            if (balance.signum() != 0) {
                errors.add(Message.of("stock.accounts.balance", "field", field, "account", account, "balance", balance));
            }
            docs.find(StockReasonHook.DOCTYPE, Map.of("account", account), 1).forEach(reason ->
                    errors.add(Message.of("stock.accounts.named-by-reason", "field", field, "account", account, "reason", reason.name())));
        });
    }

    /** A warehouse that holds stock keeps its account, or the value would stay on the old one. */
    private void checkStock(InventoryAccounts before, InventoryAccounts next, List<Message> errors) {
        for (String warehouse : stock.warehousesInStock()) {
            if (Objects.equals(before.of(warehouse), next.of(warehouse))) continue;
            boolean own = next.byWarehouse().containsKey(warehouse) || before.byWarehouse().containsKey(warehouse);
            errors.add(Message.of("stock.accounts.warehouse-in-stock", "field", own ? "warehouses" : "inventory_account",
                    "warehouse", warehouse, "current", before.of(warehouse)));
        }
    }
}
