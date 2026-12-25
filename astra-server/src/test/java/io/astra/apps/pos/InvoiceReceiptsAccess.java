package io.astra.apps.pos;

import io.astra.spi.doc.Document;
import io.astra.spi.integration.RetailInvoiceProvider.Receipt;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Test-only: what a provider would be told about a receipt, also one that no till can make yet. */
@ApplicationScoped
public class InvoiceReceiptsAccess {

    @Inject InvoiceReceipts receipts;

    public Receipt of(Document sale, Document invoice) { return receipts.of(sale, invoice, invoice, receipts.seller().orElseThrow()); }
}
