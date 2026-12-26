package io.astra.apps.erp;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A store sells from its own warehouse or from one that belongs to no store, never from another store's; a working store needs a working one. */
@ApplicationScoped
public class StoreHook implements DocLifecycleHook {

    @Inject DocumentService docs;

    @Override
    public String doctype() { return "Store"; }

    @Override
    public void beforeSave(Document store) {
        List<Message> errors = new ArrayList<>();
        Masters.requireSameCode(store, errors);
        if (!Masters.blank(store.get("default_warehouse"))) checkWarehouse(store, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    private void checkWarehouse(Document store, List<Message> errors) {
        String code = store.getString("default_warehouse");
        Document warehouse = docs.get("Warehouse", code).orElse(null);
        if (warehouse == null) return;   // the kernel reports a Link that leads nowhere
        if (!Masters.blank(warehouse.get("store")) && !warehouse.getString("store").equals(store.getString("code"))) {
            errors.add(Message.of("erp.store.warehouse-of-another", "field", "default_warehouse", "warehouse", code, "store", warehouse.getString("store")));
            return;
        }
        if (Masters.active(store) && !Masters.active(warehouse)) {
            errors.add(Message.of("erp.store.warehouse-inactive", "field", "default_warehouse", "warehouse", code));
            return;
        }
        Document before = store.name() == null ? null : docs.get("Store", store.name()).orElse(null);
        if (before != null && Objects.equals(before.getString("default_warehouse"), code) && (Masters.active(before) || !Masters.active(store))) return;
        // Someone may be giving this warehouse to another store, or closing it, right now, and neither of us sees the other's change yet.
        // Writing nothing to the version we read makes one of the two saves fail, whichever comes second.
        if (docs.updateSystemFields("Warehouse", code, warehouse.version(), Map.of()).isEmpty()) {
            errors.add(Message.of("doc.concurrent-modification", "doctype", "Warehouse", "name", code));
        }
    }
}
