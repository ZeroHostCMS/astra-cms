package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.security.Caller;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Gives the invoices of one day of business another date and has them sent, as if the accountant had saved each of them.
 *
 * <p>It takes only those that nobody can have issued. The job may ask for one at the same moment: each is held first and read
 * afterwards, so either the job finds it changed and leaves it, or this finds it being issued and leaves it out. They are held
 * in the order of their names, so that two of these never wait for each other.
 */
@ApplicationScoped
public class PosInvoiceDateHook implements DocLifecycleHook {

    static final String DOCTYPE = "PosInvoiceDate";

    /** In one transaction. What is left is counted, and another document takes it. */
    private static final int MOST = 1000;
    private static final int MOST_OF_A_DAY = 100_000;

    @Inject DocumentService docs;
    @Inject BusinessClock clock;
    @Inject Caller caller;

    @Override
    public String doctype() { return DOCTYPE; }

    @Override
    public void onSubmit(Document decision) {
        PosInvoiceHook.requireAccountant(caller);
        LocalDate sold = LocalDate.parse(decision.getString("business_date"));
        LocalDate date = LocalDate.parse(decision.getString("invoice_date"));
        if (date.isBefore(sold) || date.isAfter(clock.today())) {
            throw DocValidationException.of("pos.invoice.date-out-of-range", "field", "invoice_date", "first", sold, "last", clock.today());
        }
        // By the day alone: a shop has few days with many receipts, and with the store as well PostgreSQL may read all that it ever sold.
        List<Document> open = docs.findTogether(List.of(new Selection(PosInvoiceHook.DOCTYPE, Map.of("business_date", sold.toString()), List.of("status", "attempts", "may_exist", "open", "store"), MOST_OF_A_DAY)))
                .getFirst().stream().filter(d -> Pos.yes(d.get("open")) && (Pos.blank(decision.get("store")) || decision.getString("store").equals(d.getString("store")))).toList();
        List<String> names = open.stream().filter(PosInvoiceDateHook::free).map(Document::name).sorted().limit(MOST).toList();
        int changed = 0;
        for (String name : names) {
            docs.lock(PosInvoiceHook.DOCTYPE, name, LockMode.EXCLUSIVE);
            if (docs.get(PosInvoiceHook.DOCTYPE, name).filter(PosInvoiceDateHook::free).isEmpty()) continue;
            docs.update(PosInvoiceHook.DOCTYPE, name, Map.of("invoice_date", date.toString())).orElseThrow();
            changed++;
        }
        decision.set("changed", changed).set("left_out", open.size() - changed).set("decided_by", caller.userId()).set("decided_at", Pos.text(clock.now()));
    }

    /** No invoice that counts can exist. */
    private static boolean free(Document invoice) {
        String status = invoice.getString("status");
        if (PosInvoiceHook.ISSUED_AS_TEST.equals(status)) return true;
        return !PosInvoiceHook.mayExist(invoice) && List.of(PosInvoiceHook.PENDING, PosInvoiceHook.NO_PROVIDER, PosInvoiceHook.REFUSED).contains(status);
    }
}
