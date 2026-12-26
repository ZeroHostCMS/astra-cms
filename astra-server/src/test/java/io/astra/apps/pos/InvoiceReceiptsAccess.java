package io.astra.apps.pos;

import io.astra.spi.doc.Document;
import io.astra.spi.integration.RetailInvoiceProvider.Receipt;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/** Test-only: what a provider would be told about a receipt, also one that no till can make yet, and what the job looks up. */
@ApplicationScoped
public class InvoiceReceiptsAccess {

    @Inject InvoiceReceipts receipts;
    @Inject RetailInvoiceJob job;

    public Receipt of(Document sale, Document invoice) { return receipts.of(sale, invoice, invoice, receipts.seller().orElseThrow(), ""); }

    public Optional<Document> correction(String original, int number) { return job.correction(original, number); }

    public List<Document> waiting(String... statuses) { return job.waiting(List.of(statuses)); }
}
