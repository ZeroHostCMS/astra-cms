package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.security.Caller;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Fills in a new invoice from its receipt, and says what a person may change later: the buyer, and the date that the
 * invoice is to carry, as long as no invoice can exist. Saving one that waits or was refused, changed or not, asks for it
 * again at once.
 *
 * <p>When an invoice may exist that nobody can tell us of, only somebody who answers for the books may say that there is
 * none and have it sent again, with a reason that stays. An AI token cannot: it has no role for invoices, whatever other
 * role it holds is not enough here, and no MCP tool changes a document.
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

    /** Who answers for the books. */
    private static final List<String> ACCOUNTANTS = List.of("accountant", "admin");
    private static final String AI = "release-bot";

    /** A sale has at most 1000 returns; see {@link Returns}. */
    static final int MOST_CORRECTIONS = 1001;

    @Inject DocumentService docs;
    @Inject BusinessClock clock;
    @Inject Caller caller;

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
        invoice.set("status", PENDING).set("attempts", 0).set("open", true).set("to_check", false).set("next_attempt", Pos.text(clock.now()));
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
        boolean released = release(invoice, stored);
        boolean mayExist = attempts(stored) > 0 && !released;
        for (String field : BUYER) {
            if (Objects.equals(text(stored.get(field)), text(invoice.get(field)))) continue;
            if (PosSaleHook.RETURN.equals(stored.getString("kind"))) throw DocValidationException.of("pos.invoice.buyer-of-original", "field", field);
            // A call may have made one that nobody told us of, with the old buyer.
            if (mayExist) throw DocValidationException.of("pos.invoice.may-exist", "field", field);
        }
        if (!Objects.equals(text(stored.get("invoice_date")), text(invoice.get("invoice_date")))) {
            requireAccountant();
            if (mayExist) throw DocValidationException.of("pos.invoice.may-exist", "field", "invoice_date");
            requireDate(invoice);
        }
        if (REFUSED.equals(status) && mayExist) throw DocValidationException.of("pos.invoice.release-needed", "field", "resend_reason", "provider", stored.getString("provider"));
        if (REFUSED.equals(status) || released) invoice.set("status", PENDING).set("attempts", 0).set("tracking", null).set("asked_at", null);
        invoice.set("reason", null).set("reason_code", null).set("next_attempt", Pos.text(clock.now()));
    }

    /** Somebody says that there is no invoice after all. What they said is kept in a row, and the field is empty again. */
    private boolean release(Document invoice, Document stored) {
        if (Pos.blank(invoice.get("resend_reason"))) return false;
        requireAccountant();
        if (attempts(stored) == 0) throw DocValidationException.of("pos.invoice.nothing-to-release", "field", "resend_reason");
        List<Map<String, Object>> releases = new ArrayList<>();
        stored.rows("releases").forEach(row -> releases.add(new LinkedHashMap<>(row.data())));
        releases.add(new LinkedHashMap<>(Map.of("released_at", Pos.text(clock.now()), "released_by", caller.userId(), "reason", text(invoice.get("resend_reason")))));
        invoice.set("releases", releases).set("resend_reason", null);
        return true;
    }

    /** Not even the system itself: there has to be a person who said so. */
    private void requireAccountant() {
        if (caller.userId() == null || caller.roles().contains(AI) || ACCOUNTANTS.stream().noneMatch(caller.roles()::contains)) {
            throw new LocalizedException(403, Message.of("pos.invoice.accountant-only"));
        }
    }

    private void requireDate(Document invoice) {
        if (Pos.blank(invoice.get("invoice_date"))) return;
        LocalDate date = LocalDate.parse(invoice.getString("invoice_date"));
        if (date.isBefore(LocalDate.parse(invoice.getString("business_date"))) || date.isAfter(clock.today())) {
            throw DocValidationException.of("pos.invoice.date-out-of-range", "field", "invoice_date", "first", invoice.getString("business_date"), "last", clock.today());
        }
    }

    static int attempts(Document invoice) { return Pos.blank(invoice.get("attempts")) ? 0 : Pos.number(invoice.get("attempts")).intValueExact(); }

    private static String text(Object value) { return Pos.blank(value) ? "" : value.toString().strip(); }
}
