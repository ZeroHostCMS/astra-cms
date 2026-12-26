package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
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
 * <p>While a provider may still be working on a request nobody decides anything: a second request, or a number entered by hand,
 * could stand beside the invoice that comes of it. That ends with the invoice or with {@link #UNCLEAR}.
 *
 * <p>When an invoice may exist that nobody can tell us of, only somebody who answers for the books may say that there is
 * none and have it sent again, or enter the one that they found or made in the provider's portal, after which nothing is ever
 * sent for the receipt. Either way their reason stays. The same person decides that a receipt whose invoice was only a test
 * gets a real one. An AI token can do none of this: it has no role for invoices, whatever other role it holds is not enough
 * here, and no MCP tool changes a document.
 */
@ApplicationScoped
public class PosInvoiceHook implements DocLifecycleHook {

    static final String DOCTYPE = "PosInvoice";

    static final String PENDING = "Pending";
    static final String NO_PROVIDER = "Pending (no provider)";
    static final String ISSUING = "Issuing";
    static final String ISSUED = "Issued";
    static final String ISSUED_AS_TEST = "Issued (test)";
    static final String REFUSED = "Refused";
    static final String UNCLEAR = "Unclear";

    static final String PRODUCTION = "Production";
    static final String TEST = "Test";

    static final List<String> BUYER = List.of("buyer_name", "buyer_tax_code", "buyer_address", "buyer_email");

    /** What a person enters about an invoice made in the provider's portal. */
    private static final List<String> RECORD = List.of("record_series", "record_number", "record_reason");

    /** Who answers for the books. */
    private static final List<String> ACCOUNTANTS = List.of("accountant", "admin");

    /** A sale has at most 1000 returns; see {@link Returns}. */
    static final int MOST_CORRECTIONS = 1001;

    /** Every series has its own invoice 1, and a test environment too. */
    private static final int MOST_OF_ONE_NUMBER = 10_000;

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
        boolean recording = RECORD.stream().anyMatch(field -> !Pos.blank(invoice.get(field)));
        // What a person has entered can be corrected by a person.
        boolean settled = ISSUED.equals(status) && !(recording && Pos.yes(stored.get("recorded")));
        if (settled || ISSUING.equals(status)) throw DocValidationException.of("pos.invoice.not-now", "receipt", stored.getString("receipt_number"));
        if ((recording || !Pos.blank(invoice.get("resend_reason"))) && underWay(stored)) {
            requireAccountant(caller);
            throw DocValidationException.of("pos.invoice.under-way", "field", recording ? "record_number" : "resend_reason", "receipt", stored.getString("receipt_number"));
        }
        boolean released = !recording && release(invoice, stored);
        boolean onlyTest = ISSUED_AS_TEST.equals(status);
        if (onlyTest) requireAccountant(caller);
        boolean mayExist = mayExist(stored) && !released && !onlyTest;
        for (String field : BUYER) {
            if (Objects.equals(text(stored.get(field)), text(invoice.get(field)))) continue;
            if (PosSaleHook.RETURN.equals(stored.getString("kind"))) throw DocValidationException.of("pos.invoice.buyer-of-original", "field", field);
            // A call may have made one that nobody told us of, with the old buyer.
            if (mayExist) throw DocValidationException.of("pos.invoice.may-exist", "field", field);
        }
        if (recording) {
            requireDate(invoice);   // of the invoice that exists, so it is entered with it
            record(invoice, stored, mayExist);
            return;
        }
        if (!Objects.equals(text(stored.get("invoice_date")), text(invoice.get("invoice_date")))) {
            requireAccountant(caller);
            if (mayExist) throw DocValidationException.of("pos.invoice.may-exist", "field", "invoice_date");
            requireDate(invoice);
        }
        if (UNCLEAR.equals(status) && mayExist) throw DocValidationException.of("pos.invoice.release-needed", "field", "resend_reason", "provider", stored.getString("provider"));
        if (REFUSED.equals(status) || released || onlyTest) {
            forget(invoice);
            invoice.set("status", PENDING).set("environment", null).set("may_exist", released && !onlyTest);
        }
        invoice.set("reason", null).set("reason_code", null).set("next_attempt", Pos.text(clock.now()));
    }

    /** As if nobody had ever been asked. */
    private static void forget(Document invoice) {
        invoice.set("attempts", 0).set("to_check", false);
        for (String field : List.of("tracking", "asked_at", "first_asked", "sent_to", "series", "number", "authority_code", "lookup_code", "issued_at")) invoice.set(field, null);
    }

    /** Somebody says that there is no invoice after all. What they said is kept in a row, and the field is empty again. */
    private boolean release(Document invoice, Document stored) {
        if (Pos.blank(invoice.get("resend_reason"))) return false;
        requireAccountant(caller);
        if (!mayExist(stored)) throw DocValidationException.of("pos.invoice.nothing-to-release", "field", "resend_reason");
        decided(invoice, stored, "Send again", text(invoice.get("resend_reason")));
        invoice.set("resend_reason", null);
        return true;
    }

    /** The invoice exists and was not made from here. It is as good as issued, so nobody is asked for it any more. */
    private void record(Document invoice, Document stored, boolean mayExist) {
        requireAccountant(caller);
        for (String field : RECORD) if (Pos.blank(invoice.get(field))) throw DocValidationException.of("pos.invoice.record-incomplete", "field", field);
        if (!Pos.blank(invoice.get("resend_reason"))) throw DocValidationException.of("pos.invoice.record-or-send", "field", "resend_reason");
        String series = text(invoice.get("record_series"));
        String number = text(invoice.get("record_number"));
        // Whoever enters the same one at the same moment waits here, and then finds it. No document has this name.
        docs.takeTurn(DOCTYPE, "number " + number, LockMode.EXCLUSIVE);
        // By the number alone: nearly every invoice is of the same environment, and PostgreSQL may take that index and read them all.
        docs.findTogether(List.of(new Selection(DOCTYPE, Map.of("number", number), List.of("series", "environment", "receipt_number"), MOST_OF_ONE_NUMBER))).getFirst().stream()
                .filter(other -> !other.name().equals(stored.name()) && PRODUCTION.equals(other.getString("environment")) && series.equals(text(other.get("series")))).findFirst().ifPresent(other -> {
                    throw DocValidationException.of("pos.invoice.number-taken", "field", "record_number", "number", series + " " + number, "receipt", other.getString("receipt_number"));
                });
        decided(invoice, stored, "Entered by hand", series + " " + number + ": " + text(invoice.get("record_reason")));
        forget(invoice);
        invoice.set("status", ISSUED).set("recorded", true).set("may_exist", mayExist).set("open", false).set("environment", PRODUCTION).set("provider", null).set("series", series).set("number", number);
        for (String field : List.of("reason", "reason_code", "next_attempt")) invoice.set(field, null);
        for (String field : RECORD) invoice.set(field, null);
    }

    private void decided(Document invoice, Document stored, String decision, String reason) {
        List<Map<String, Object>> rows = new ArrayList<>();
        stored.rows("releases").forEach(row -> rows.add(new LinkedHashMap<>(row.data())));
        rows.add(new LinkedHashMap<>(Map.of("released_at", Pos.text(clock.now()), "released_by", caller.userId(), "decision", decision, "reason", reason)));
        invoice.set("releases", rows);
    }

    /** Not even the system itself: there has to be a person who said so. */
    static void requireAccountant(Caller caller) {
        if (caller.userId() == null || Pos.isAgent(caller) || ACCOUNTANTS.stream().noneMatch(caller.roles()::contains)) {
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

    /** Whether a request that nobody knows the end of may have made one, also before somebody had it sent again. */
    static boolean mayExist(Document invoice) { return attempts(invoice) > 0 || Pos.yes(invoice.get("may_exist")); }

    /** Asked for, and neither answered nor given up. {@link RetailInvoiceJob} lets this last a day at most. */
    private static boolean underWay(Document invoice) { return attempts(invoice) > 0 && List.of(PENDING, NO_PROVIDER).contains(invoice.getString("status")); }

    static int attempts(Document invoice) { return Pos.blank(invoice.get("attempts")) ? 0 : Pos.number(invoice.get("attempts")).intValueExact(); }

    private static String text(Object value) { return Pos.blank(value) ? "" : value.toString().strip(); }
}
