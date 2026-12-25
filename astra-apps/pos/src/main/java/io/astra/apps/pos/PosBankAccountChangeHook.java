package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Map;

/**
 * Keeps the record of who changed a bank account true: a change is written when the account is saved, and never otherwise.
 * No role may create or write one. This also refuses code of the server that tries, and no field is declared read-only,
 * because those can be set without a hook being asked.
 */
@ApplicationScoped
public class PosBankAccountChangeHook implements DocLifecycleHook {

    static final String DOCTYPE = "PosBankAccountChange";

    private static final ScopedValue<Boolean> RECORDING = ScopedValue.newInstance();

    /** Writes a change in the transaction that saves the account, so that there is never one without the other. */
    static void record(DocumentService docs, Map<String, Object> change, String user) {
        ScopedValue.where(RECORDING, true).run(() -> docs.insert(DOCTYPE, change, user));
    }

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void beforeSave(Document change) {
        if (!RECORDING.isBound()) throw DocValidationException.of("pos.bank.change-fixed");
    }
}
