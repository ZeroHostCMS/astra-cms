package io.astra.apps.pos;

import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;

/**
 * Gives every submitted receipt its {@link PosInvoiceHook PosInvoice}, in the transaction of the receipt: there is never
 * one without the other. It asks for no provider and calls nobody.
 *
 * <p>It listens to PosSaleCost, which every submitted receipt writes once it has its locks, and not to PosSale, because
 * hooks of one DocType run in no particular order. Here the receipt is held, so of two submits only one gets this far;
 * and for a return the original is held too, so the returns of one sale are numbered one after the other.
 */
@ApplicationScoped
public class InvoiceOfReceiptHook implements DocLifecycleHook {

    @Inject DocumentService docs;

    @Override
    public String doctype() { return Pos.COST; }

    /** For whoever the receipt belongs to, so that a cashier can read the invoices of their own receipts. */
    @Override
    public void afterSave(Document cost) {
        if (cost.version() > 1) return;   // changed afterwards; its receipt has an invoice
        docs.insert(PosInvoiceHook.DOCTYPE, Map.of("receipt", cost.getString("sale")), cost.owner());
    }
}
