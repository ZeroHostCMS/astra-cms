package io.astra.apps.pos;

import io.astra.spi.app.PluginException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.i18n.RequestLocale;
import io.astra.spi.integration.RetailInvoiceProvider;
import io.astra.spi.integration.RetailInvoiceProvider.Earlier;
import io.astra.spi.integration.RetailInvoiceProvider.Invoice;
import io.astra.spi.integration.RetailInvoiceProvider.Original;
import io.astra.spi.integration.RetailInvoiceProvider.Receipt;
import io.astra.spi.integration.RetailInvoiceProvider.Remark;
import io.astra.spi.integration.RetailInvoiceProvider.Seller;
import io.astra.spi.integration.RetailInvoiceProvider.Status;
import io.astra.spi.job.TenantJob;
import io.astra.spi.release.Releases;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Has the invoices of receipts issued by the tenant's provider (slot {@code einvoice.retail}).
 *
 * <p><b>Never two invoices for one receipt.</b> A pod claims an invoice, which only one can, and commits that before it
 * calls. The claim runs out after {@link #CLAIM}, so the invoice of a pod that died is taken over; a pod that comes back
 * late finds that its claim is gone and writes nothing. Whoever asks again asks for the same receipt ID, which a provider
 * must answer with the invoice it already made, and says when a call before got no answer. That holds for one service only: when an earlier call to another app may
 * have made an invoice, a person has to look there first.
 */
@ApplicationScoped
public class RetailInvoiceJob implements TenantJob {

    private static final Logger LOG = Logger.getLogger(RetailInvoiceJob.class);

    /** Longer than a provider may take to answer. */
    static final Duration CLAIM = Duration.ofMinutes(2);

    private static final Duration FIRST_PAUSE = Duration.ofSeconds(10);
    private static final Duration LONGEST_PAUSE = Duration.ofMinutes(10);
    /** While the provider takes no calls, and for an invoice that waits for something else, which wakes it when it can. */
    private static final Duration WAIT = Duration.ofSeconds(30);

    /** The pods share the work. An invoice that its pod has left this long is taken by any of them. */
    private static final Duration STEAL_AFTER = Duration.ofSeconds(10);

    /** One run holds up the other jobs of the pod, so it starts no more calls after this long. */
    private static final Duration LONGEST_RUN = Duration.ofSeconds(5);
    private static final int PARALLEL = 8;
    private static final int MOST_WAITING = 10_000;
    private static final int LONGEST_REASON = 2000;

    private static final List<String> READ = List.of("status", "next_attempt", "provider", "attempts", "tracking", "asked_at");

    @Inject DocumentService docs;
    @Inject Releases releases;
    @Inject InvoiceReceipts receipts;
    @Inject BusinessClock clock;
    @Inject Messages messages;
    @Inject TenantProfile tenant;

    /** The invoice cannot be asked for yet, and nobody was called. */
    private static final class NotYet extends LocalizedException {
        NotYet(Message why) { super(409, why); }
    }

    @Override
    public String name() { return "retail-invoice"; }

    @Override
    public void run() {
        Optional<Releases.Bound<RetailInvoiceProvider>> provider = releases.plugin(RetailInvoiceSlot.SLOT, null, RetailInvoiceProvider.class);
        if (provider.isEmpty()) {
            for (Document waiting : waiting(List.of(PosInvoiceHook.PENDING))) {
                docs.updateSystemFields(PosInvoiceHook.DOCTYPE, waiting.name(), waiting.version(), fields("status", PosInvoiceHook.NO_PROVIDER, "reason", null, "reason_code", null));
            }
            return;
        }
        List<Document> due = new ArrayList<>(waiting(List.of(PosInvoiceHook.PENDING, PosInvoiceHook.NO_PROVIDER, PosInvoiceHook.ISSUING, PosInvoiceHook.REFUSED)));
        OffsetDateTime now = clock.now().toOffsetDateTime();
        String release = release(provider.get());
        due.removeIf(d -> PosInvoiceHook.REFUSED.equals(d.getString("status"))
                // Another release may accept it. Not when an invoice may exist elsewhere: only a person can settle that.
                ? release.equals(d.getString("provider")) || PosInvoiceHook.attempts(d) > 0
                : next(d).isAfter(now));
        due.sort(Comparator.comparing(RetailInvoiceJob::next));   // whoever waits longest; one that failed goes to the back
        work(mine(due, now), provider.get());
    }

    private List<Document> waiting(List<String> statuses) {
        return docs.findTogether(statuses.stream().map(s -> new Selection(PosInvoiceHook.DOCTYPE, Map.of("status", s), READ, MOST_WAITING)).toList())
                .stream().flatMap(List::stream).toList();
    }

    private List<Document> mine(List<Document> due, OffsetDateTime now) {
        List<String> pods = releases.livePods();
        int me = Math.max(0, pods.indexOf(releases.pod()));
        return due.stream().filter(d -> Math.floorMod(d.name().hashCode(), pods.size()) == me || next(d).isBefore(now.minus(STEAL_AFTER))).toList();
    }

    private void work(List<Document> due, Releases.Bound<RetailInvoiceProvider> provider) {
        if (due.isEmpty()) return;
        String current = TenantContext.require();
        Locale locale = RequestLocale.locale();   // scoped values do not follow work onto another executor's threads
        Semaphore slots = new Semaphore(PARALLEL);
        AtomicBoolean unreachable = new AtomicBoolean();
        long started = System.nanoTime();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Document seen : due) {
                slots.acquireUninterruptibly();
                if (unreachable.get() || System.nanoTime() - started > LONGEST_RUN.toNanos()) return;
                threads.submit(() -> {
                    try {
                        TenantContext.run(current, () -> RequestLocale.run(locale, null, () -> follow(seen, provider, unreachable)));
                    } catch (RuntimeException e) {
                        // The others go on. This one is taken up again when its claim runs out.
                        LOG.warnf("invoice of receipt %s: %s", seen.name(), e);
                    } finally {
                        slots.release();
                    }
                });
            }
        }
    }

    private void follow(Document seen, Releases.Bound<RetailInvoiceProvider> provider, AtomicBoolean unreachable) {
        int before = PosInvoiceHook.attempts(seen);
        String former = Pos.blank(seen.get("provider")) ? "" : seen.getString("provider");
        if (before > 0 && !former.startsWith(provider.app() + "@")) {
            docs.updateSystemFields(PosInvoiceHook.DOCTYPE, seen.name(), seen.version(), because(Message.of("pos.invoice.other-provider", "former", former,
                    "current", release(provider)), "status", PosInvoiceHook.REFUSED));
            return;
        }
        Document claimed = docs.updateSystemFields(PosInvoiceHook.DOCTYPE, seen.name(), seen.version(), fields("status", PosInvoiceHook.ISSUING, "reason", null, "reason_code", null,
                "provider", release(provider), "attempts", before + 1, "asked_at", in(Duration.ZERO), "next_attempt", in(CLAIM))).orElse(null);
        if (claimed == null) return;   // another pod or a person was faster
        Map<String, Object> result;
        boolean issued = false;
        try {
            Invoice answer = ask(claimed, seen, provider.target());
            issued = answer.status() == Status.ISSUED;
            result = issued ? issued(answer) : processing(answer, before, provider);
        } catch (NotYet e) {
            result = notAsked(seen, e.localized());
        } catch (PluginException e) {
            result = failed(e, seen);
            if ("open".equals(e.reason())) unreachable.set(true);
        } catch (RuntimeException e) {
            LOG.warnf(e, "invoice of receipt %s", claimed.name());
            result = later(pause(before), Message.of("pos.invoice.not-prepared", "cause", Message.of(e)));
        }
        if (docs.updateSystemFields(PosInvoiceHook.DOCTYPE, claimed.name(), claimed.version(), result).isEmpty()) {
            LOG.infof("invoice of receipt %s: the claim ran out before the answer came; whoever took over gets the same answer", claimed.name());
            return;
        }
        if (issued) wakeNext(claimed);
    }

    private Map<String, Object> processing(Invoice answer, int before, Releases.Bound<?> provider) {
        Map<String, Object> waits = later(pause(before), Message.of("pos.invoice.processing", "provider", release(provider)));
        if (answer.remark() != null) waits.putAll(remark(answer.remark()));
        waits.put("tracking", answer.tracking());
        waits.put("asked_at", null);
        return waits;
    }

    /** Nothing was sent, so what is known of the calls before stays as it was. */
    private Map<String, Object> notAsked(Document seen, Message why) {
        Map<String, Object> waits = later(WAIT, why);
        waits.put("attempts", PosInvoiceHook.attempts(seen));
        waits.put("asked_at", seen.get("asked_at"));
        return waits;
    }

    private Map<String, Object> failed(PluginException e, Document seen) {
        return switch (e.reason()) {
            // The provider says that there is no invoice.
            case "refused" -> because(e.localized(), "status", PosInvoiceHook.REFUSED, "attempts", 0, "tracking", null, "asked_at", null);
            // The plugin was not called, or says that it sent nothing.
            case "open", "rejected", "later" -> notAsked(seen, e.localized());
            default -> later(pause(PosInvoiceHook.attempts(seen)), e.localized());
        };
    }

    /** @param seen the invoice before it was claimed for this call, with what is known of the calls before */
    private Invoice ask(Document invoice, Document seen, RetailInvoiceProvider provider) {
        Seller seller = receipts.seller().orElseThrow(() -> new NotYet(Message.of("pos.invoice.no-company")));
        Document sale = docs.get(Pos.SALE, invoice.getString("receipt")).orElseThrow();
        Original original = null;
        Document buyer = invoice;
        if (PosSaleHook.isReturn(sale)) {
            buyer = issuedBefore(invoice);
            original = new Original(buyer.name(), buyer.getString("receipt_number"), invoice(buyer), Pos.number(invoice.get("correction")).intValueExact());
        }
        Receipt receipt = receipts.of(sale, invoice, buyer, seller);
        Invoice answer;
        if (PosInvoiceHook.attempts(seen) > 0) answer = provider.resume(receipt, original, earlier(seen));
        else answer = original == null ? provider.issue(receipt) : provider.correct(receipt, original);
        requireComplete(answer);
        return answer;
    }

    private static Earlier earlier(Document seen) {
        String unanswered = seen.getString("asked_at");
        return new Earlier(Pos.blank(seen.get("tracking")) ? null : seen.getString("tracking"), Pos.blank(unanswered) ? null : OffsetDateTime.parse(unanswered));
    }

    /** The invoice of the sale that a return belongs to, once it and all corrections before this one are issued. */
    private Document issuedBefore(Document invoice) {
        String original = invoice.getString("original");
        Document first = docs.get(PosInvoiceHook.DOCTYPE, original).orElseThrow(() -> new NotYet(Message.of("pos.invoice.original-missing", "original", original)));
        requireIssued(first);
        int correction = Pos.number(invoice.get("correction")).intValueExact();
        if (correction > 1) requireIssued(correction(original, correction - 1).orElseThrow());
        return first;
    }

    private static void requireIssued(Document earlier) {
        if (!PosInvoiceHook.ISSUED.equals(earlier.getString("status"))) throw new NotYet(Message.of("pos.invoice.waits-for", "receipt", earlier.getString("receipt_number")));
    }

    private Optional<Document> correction(String original, int number) {
        return docs.find(PosInvoiceHook.DOCTYPE, Map.of("original", original, "correction", String.valueOf(number)), 1).stream().findFirst();
    }

    /** The next correction of the same sale need not wait for its turn to come round. */
    private void wakeNext(Document invoice) {
        boolean back = PosSaleHook.RETURN.equals(invoice.getString("kind"));
        String original = back ? invoice.getString("original") : invoice.name();
        int next = back ? Pos.number(invoice.get("correction")).intValueExact() + 1 : 1;
        correction(original, next).filter(d -> PosInvoiceHook.PENDING.equals(d.getString("status")) && PosInvoiceHook.attempts(d) == 0)
                .ifPresent(d -> docs.updateSystemFields(PosInvoiceHook.DOCTYPE, d.name(), d.version(), fields("next_attempt", in(Duration.ZERO))));
    }

    private static void requireComplete(Invoice answer) {
        if (answer != null && answer.status() == Status.PROCESSING) return;
        if (answer == null || answer.status() == null || Pos.blank(answer.number()) || answer.issuedAt() == null) {
            throw new LocalizedException(502, Message.of("pos.invoice.answer-incomplete"));
        }
    }

    private static Map<String, Object> issued(Invoice answer) {
        Map<String, Object> done = fields("status", PosInvoiceHook.ISSUED, "open", false, "to_check", answer.remark() != null, "next_attempt", null, "tracking", null, "asked_at", null, "series", answer.series(), "number", answer.number(),
                "authority_code", answer.authorityCode(), "lookup_code", answer.lookupCode(), "issued_at", Pos.text(answer.issuedAt().toZonedDateTime()));
        done.putAll(remark(answer.remark()));
        return done;
    }

    private static Invoice invoice(Document d) {
        return new Invoice(Status.ISSUED, d.getString("series"), d.getString("number"), d.getString("authority_code"), d.getString("lookup_code"),
                OffsetDateTime.parse(d.getString("issued_at")));
    }

    private Map<String, Object> later(Duration pause, Message why) {
        return because(why, "status", PosInvoiceHook.PENDING, "next_attempt", in(pause));
    }

    /** Twice as long after every call that led to nothing. */
    private static Duration pause(int before) {
        Duration pause = FIRST_PAUSE.multipliedBy(1L << Math.min(before, 10));
        return pause.compareTo(LONGEST_PAUSE) > 0 ? LONGEST_PAUSE : pause;
    }

    private String in(Duration pause) { return Pos.text(clock.now().plus(pause)); }

    /** In the tenant's language, as something that can be kept whatever a plugin put into it. */
    private String said(Message why) { return kept(messages.text(why, tenant.defaultLocale())); }

    /** The reason as a sentence, and its code, by which people list the invoices with the same one. */
    private Map<String, Object> because(Message why, Object... namesAndValues) {
        Map<String, Object> out = fields(namesAndValues);
        // What a plugin says is wrapped by its host, which passes the plugin's own code on.
        String code = "plugin.refused".equals(why.code()) && why.params().get("code") instanceof String own ? own : why.code();
        out.put("reason", said(why));
        out.put("reason_code", kept(code));
        return out;
    }

    private static Map<String, Object> remark(Remark remark) {
        return remark == null ? fields("reason", null, "reason_code", null) : fields("reason", kept(remark.text()), "reason_code", kept(remark.code()));
    }

    private static String kept(String said) {
        if (Pos.blank(said)) return null;
        String text = said.replace("\0", "");
        return text.length() <= LONGEST_REASON ? text : text.substring(0, LONGEST_REASON);
    }

    private static OffsetDateTime next(Document d) { return Pos.blank(d.get("next_attempt")) ? OffsetDateTime.MIN : OffsetDateTime.parse(d.getString("next_attempt")); }

    private static String release(Releases.Bound<?> provider) { return provider.app() + "@" + provider.version(); }

    /** Name, value, name, value; a value may be null, which empties the field. */
    private static Map<String, Object> fields(Object... namesAndValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) out.put((String) namesAndValues[i], namesAndValues[i + 1]);
        return out;
    }
}
