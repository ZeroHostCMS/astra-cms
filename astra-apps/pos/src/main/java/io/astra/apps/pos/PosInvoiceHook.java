package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Fills in a new invoice from its receipt, and says what a person may change later: the buyer, as long as no invoice can
 * exist. Saving one that waits or was refused, changed or not, asks for it again at once.
 */
@ApplicationScoped
public class PosInvoiceHook implements DocLifecycleHook {

    static final String DOCTYPE = "PosInvoice";

    static final String PENDING = "Pending";
    static final String NO_PROVIDER = "Pending (no provider)";
    static final String ISSUING = "Issuing";
    static final String ISSUED = "Issued";
    static final String REFUSED = "Refused";

    static final List<String> BUYER = List.of("buyer_name", "buyer_tax_code", "buyer_address", "buyer_email");

    /** A sale has at most 1000 returns; see {@link Returns}. */
    static final int MOST_CORRECTIONS = 1001;

    @Inject DocumentService docs;
    @Inject BusinessClock clock;

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void beforeSave(Document invoice) {
        if (invoice.name() == null) fill(invoice);
        else askAgain(invoice, docs.get(DOCTYPE, invoice.name()).orElseThrow());
    }

    private void fill(Document invoice) {
        Document sale = docs.get(Pos.SALE, invoice.getString("receipt")).orElseThrow();
        invoice.set("receipt_number", sale.getString("printed_number")).set("kind", sale.getString("kind"));
        for (String field : List.of("shift", "store", "business_date")) invoice.set(field, sale.getString(field));
        Optional<Document> first = Optional.empty();
        if (PosSaleHook.isReturn(sale)) {
            String original = sale.getString("original");
            first = docs.get(DOCTYPE, original);
            int earlier = docs.findTogether(List.of(new Selection(DOCTYPE, Map.of("original", original), List.of(), MOST_CORRECTIONS))).getFirst().size();
            invoice.set("original", original).set("correction", earlier + 1);
        } else {
            for (String field : BUYER) if (!Pos.blank(sale.get(field))) invoice.set(field, sale.getString(field).strip());
        }
        invoice.set("tax_method", first.map(f -> f.getString("tax_method")).orElseGet(() -> taxMethod(sale)));
        invoice.set("status", PENDING).set("attempts", 0).set("next_attempt", Pos.text(clock.now()));
    }

    /** What the receipt was made with. A company may change its method before the invoice is issued. */
    private String taxMethod(Document sale) {
        if (sale.rows("lines").stream().anyMatch(l -> !Pos.blank(l.get("tax_rate")))) return "Deduction";
        return docs.get("Company", "company").map(c -> c.getString("tax_method")).orElse(null);
    }

    private void askAgain(Document invoice, Document stored) {
        if (!stored.getString("receipt").equals(invoice.getString("receipt"))) throw DocValidationException.of("pos.invoice.receipt-fixed", "field", "receipt");
        String status = stored.getString("status");
        if (ISSUED.equals(status) || ISSUING.equals(status)) throw DocValidationException.of("pos.invoice.not-now", "receipt", stored.getString("receipt_number"));
        for (String field : BUYER) {
            if (Objects.equals(text(stored.get(field)), text(invoice.get(field)))) continue;
            if (PosSaleHook.RETURN.equals(stored.getString("kind"))) throw DocValidationException.of("pos.invoice.buyer-of-original", "field", field);
            // Refused means that there is none. Otherwise a call may have made one that nobody told us of, with the old buyer.
            if (!REFUSED.equals(status) && attempts(stored) > 0) throw DocValidationException.of("pos.invoice.may-exist", "field", field);
        }
        if (REFUSED.equals(status)) invoice.set("status", PENDING).set("attempts", 0).set("tracking", null).set("asked_at", null);
        invoice.set("reason", null).set("next_attempt", Pos.text(clock.now()));
    }

    static int attempts(Document invoice) { return Pos.blank(invoice.get("attempts")) ? 0 : Pos.number(invoice.get("attempts")).intValueExact(); }

    private static String text(Object value) { return Pos.blank(value) ? "" : value.toString().strip(); }
}
