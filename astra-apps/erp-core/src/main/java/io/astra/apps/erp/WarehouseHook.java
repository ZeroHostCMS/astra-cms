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

/** A warehouse cannot be given to one store while it is the default of another, or closed while a working store sells from it; see {@link StoreHook} for the other side. */
@ApplicationScoped
public class WarehouseHook implements DocLifecycleHook {

    @Inject DocumentService docs;

    @Override
    public String doctype() { return "Warehouse"; }

    @Override
    public void beforeSave(Document warehouse) {
        List<Message> errors = new ArrayList<>();
        Masters.requireSameCode(warehouse, errors);
        if (warehouse.name() != null && !Masters.blank(warehouse.get("store"))) {
            String store = warehouse.getString("store");
            // Two are enough: at most one of them is the new owner.
            docs.find("Store", Map.of("default_warehouse", warehouse.name()), 2).stream().filter(s -> !s.name().equals(store)).findFirst()
                    .ifPresent(s -> errors.add(Message.of("erp.warehouse.default-elsewhere", "field", "store", "warehouse", warehouse.name(), "store", s.name())));
        }
        if (warehouse.name() != null && !Masters.active(warehouse)) {
            docs.find("Store", Map.of("default_warehouse", warehouse.name(), "active", "true"), 1).stream().findFirst()
                    .ifPresent(s -> errors.add(Message.of("erp.warehouse.in-use", "field", "active", "warehouse", warehouse.name(), "store", s.name())));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }
}
