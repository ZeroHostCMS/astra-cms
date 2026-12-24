package io.astra.apps.stock;

import io.astra.spi.doc.Document;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** What the tenant's InventoryAccounts document says, ready to post with. */
record InventoryAccounts(String inventory, Map<String, String> byWarehouse, String costOfGoodsSold, String receiptCounterpart,
                         String issueExpense, String countShortage, String countSurplus) {

    static final String DOCTYPE = "InventoryAccounts";

    /** The name of the only document of its kind. */
    static final String NAME = "inventory-accounts";

    static InventoryAccounts of(Document doc) {
        Map<String, String> byWarehouse = new HashMap<>();
        for (Document.Row row : doc.rows("warehouses")) byWarehouse.put(row.getString("warehouse"), row.getString("inventory_account"));
        return new InventoryAccounts(doc.getString("inventory_account"), byWarehouse, doc.getString("cost_of_goods_sold"),
                doc.getString("receipt_counterpart"), doc.getString("issue_expense"), doc.getString("count_shortage"), doc.getString("count_surplus"));
    }

    /** The account that holds the value of a warehouse's stock. */
    String of(String warehouse) { return byWarehouse.getOrDefault(warehouse, inventory); }

    /** The inventory accounts, each once. */
    Set<String> inventoryAccounts() {
        Set<String> all = new LinkedHashSet<>(byWarehouse.values());
        all.add(inventory);
        return all;
    }

    boolean holdsStock(String account) { return account.equals(inventory) || byWarehouse.containsValue(account); }
}
