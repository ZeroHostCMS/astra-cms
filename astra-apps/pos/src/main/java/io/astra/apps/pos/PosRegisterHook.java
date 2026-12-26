package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** A register sells for one store, from that store's warehouse or from one that no store owns. */
@ApplicationScoped
public class PosRegisterHook implements DocLifecycleHook {

    /** Without a dash, which separates the parts of a receipt number. */
    private static final Pattern PREFIX = Pattern.compile("[A-Z0-9]{1,8}");

    @Inject DocumentService docs;

    @Override
    public String doctype() { return Pos.REGISTER; }

    @Override
    public void beforeSave(Document register) {
        List<Message> errors = new ArrayList<>();
        String prefix = register.getString("receipt_prefix");
        if (prefix == null || !PREFIX.matcher(prefix).matches()) {
            errors.add(Message.of("pos.register.prefix-invalid", "field", "receipt_prefix"));
        } else if (register.name() != null && !register.name().equals(prefix)) {
            errors.add(Message.of("pos.register.prefix-fixed", "field", "receipt_prefix", "current", register.name()));
        }
        if (!Pos.yes(register.get("takes_cash")) && !Pos.yes(register.get("takes_vietqr"))) {
            errors.add(Message.of("pos.register.no-payment-method", "field", "takes_cash"));
        }
        Pos.checkLength("device", register.get("device"), DeviceCode.MOST_TEXT, errors);
        if (Pos.active(register.get("active"))) checkPlace(docs, register, "store", "warehouse", errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        keepFingerprint(register);
    }

    /** Everybody who sells reads registers, and whoever knows the code of a device can open a shift in its place. */
    private void keepFingerprint(Document register) {
        String device = register.getString("device");
        if (Pos.blank(device)) return;
        String stored = register.name() == null ? null : docs.get(Pos.REGISTER, register.name()).orElseThrow().getString("device");
        // Only what is stored already is taken for a fingerprint. Sent as a code it is hashed like any other, so it opens nothing.
        if (!device.equals(stored) || !DeviceCode.isFingerprint(stored)) register.set("device", DeviceCode.fingerprint(device));
    }

    /**
     * Whether the register can sell where it stands. Stores and warehouses change after a register was saved, so a shift
     * asks again when it opens.
     *
     * @param storeField     what to name in an error about the store
     * @param warehouseField what to name in an error about the warehouse
     */
    static void checkPlace(DocumentService docs, Document register, String storeField, String warehouseField, List<Message> errors) {
        String store = register.getString("store");
        String code = register.getString("warehouse");
        if (Pos.blank(store)) errors.add(Message.of("doctype.field.required", "field", storeField));   // an overlay may have made them optional
        if (Pos.blank(code)) errors.add(Message.of("doctype.field.required", "field", warehouseField));
        if (Pos.blank(store) || Pos.blank(code)) return;
        docs.get("Store", store).filter(s -> !Pos.active(s.get("active")))   // the kernel reports a Link that leads nowhere
                .ifPresent(s -> errors.add(Message.of("pos.register.store-inactive", "field", storeField, "store", store)));
        docs.get("Warehouse", code).ifPresent(warehouse -> {
            if (!Pos.active(warehouse.get("active"))) errors.add(Message.of("pos.register.warehouse-inactive", "field", warehouseField, "warehouse", code));
            if (!Pos.blank(warehouse.get("store")) && !store.equals(warehouse.getString("store"))) {
                errors.add(Message.of("pos.register.warehouse-of-another", "field", warehouseField, "warehouse", code, "store", warehouse.getString("store")));
            }
        });
    }
}
