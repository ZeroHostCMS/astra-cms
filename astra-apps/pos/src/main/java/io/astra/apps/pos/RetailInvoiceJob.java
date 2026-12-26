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
import io.astra.spi.integration.RetailInvoiceProvider.Destination;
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
import java.util.function.Supplier;

/**
 * Has the invoices of receipts issued by the tenant's provider (slot {@code einvoice.retail}).
 *
 * <p><b>Never two invoices for one receipt.</b> A pod claims an invoice, which only one can, and commits that before it
 * calls. The claim runs out after {@link #CLAIM}, so the invoice of a pod that died is taken over; a pod that comes back
 * late finds that its claim is gone and writes nothing. Whoever asks again asks for the same receipt ID, which a provider
 * must answer with the invoice it already made, and says when a call before got no answer.
 *
 * <p>That holds for one account of one service only, so the claim also says where the call goes. When an earlier call went
 * elsewhere, nothing is sent: the invoice is {@code Unclear} until things are as they were or a person has looked there.
 * An invoice is {@code Refused} only when no request can have made one. A refusal speaks of its own request and not of an
 * earlier one whose end nobody knows, so after such a one it is {@code Unclear} as well.
 *
 * <p>People decide nothing while a request is under way, so none is under way for longer than {@link #LONGEST_WORK}.
 *
 * <p><b>No shop waits for another one.</b> The run of each tenant goes on by itself, calls a limited number at once and starts
 * none after {@link #LONGEST_RUN}. A provider that does not answer thus keeps up only the shop that asked it. The shops
 * share the database, a few at a time and in the order they came, and never hold it while they wait for a provider.
 */
@ApplicationScoped
public class RetailInvoiceJob implements TenantJob {

    private static final Logger LOG = Logger.getLogger(RetailInvoiceJob.class);

    /** Longer than a provider may take to answer. */
    static final Duration CLAIM = Duration.ofMinutes(2);

    private static final Duration FIRST_PAUSE = Duration.ofSeconds(10);
    private static final Duration LONGEST_PAUSE = Duration.ofMinutes(10);
    /** After this nobody waits for the provider alone any more. Providers that know their service better give up earlier. */
    private static final Duration LONGEST_WORK = Duration.ofDays(1);
    /** Longer than a service works on a request. When it cannot be asked any more, a request counts as under way for this long after the last call. */
    private static final Duration LONGEST_UNASKED = Duration.ofMinutes(130);
    /** While the provider takes no calls, and for an invoice that waits for something else, which wakes it when it can. */
    private static final Duration WAIT = Duration.ofSeconds(30);

    /** The pods share the work. An invoice that its pod has left this long is taken by any of them. */
    private static final Duration STEAL_AFTER = Duration.ofSeconds(10);

    /** A run takes what is due when it starts, so it ends after a while for what came later to have its turn. */
    private static final Duration LONGEST_RUN = Duration.ofSeconds(5);
    /** Calls at once for one tenant. */
    private static final int PARALLEL = 8;
    /** Steps in the database at once for all tenants of this pod: a small part of its connections. Whoever waits is served in turn. */
    private static final Semaphore DATABASE = new Semaphore(4, true);
    private static final int MOST_WAITING = 10_000;
    private static final int LONGEST_REASON = 2000;

    private static final List<String> READ = List.of("status", "next_attempt", "provider", "attempts", "tracking", "asked_at", "first_asked", "sent_to", "environment", "reason_code");

    /** What tells whether a correction is issued, or can be woken. */
    private static final List<String> CORRECTION = List.of("receipt_number", "correction", "status", "environment", "attempts");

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

    /** No provider can make this invoice, and nobody was called. */
    private static final class NotHere extends LocalizedException {
        NotHere(Message why) { super(409, why); }
    }

    /** What a provider is told about a receipt. */
    private record Request(Receipt receipt, Original original) { }

    /** Who is asked in this run, and where the calls go. */
    private record Desk(Releases.Bound<RetailInvoiceProvider> provider, Destination to) {
        String release() { return RetailInvoiceJob.release(provider); }
        String environment() { return to.test() ? PosInvoiceHook.TEST : PosInvoiceHook.PRODUCTION; }
    }

    @Override
    public String name() { return "retail-invoice"; }

    @Override
    public boolean apart() { return true; }

    @Override
    public void run() {
        Optional<Releases.Bound<RetailInvoiceProvider>> provider = database(() -> releases.plugin(RetailInvoiceSlot.SLOT, null, RetailInvoiceProvider.class));
        if (provider.isEmpty()) {
            database(() -> {
                for (Document waiting : waiting(List.of(PosInvoiceHook.PENDING, PosInvoiceHook.ISSUING))) {
                    boolean asked = PosInvoiceHook.attempts(waiting) > 0;
                    if (asked && mayBeWorkedOn(waiting)) continue;
                    // Nobody is left who could find out what became of it.
                    Map<String, Object> left = !asked ? fields("status", PosInvoiceHook.NO_PROVIDER, "reason", null, "reason_code", null)
                            : because(Message.of("pos.invoice.provider-gone", "former", text(waiting.get("provider"))), "status", PosInvoiceHook.UNCLEAR, "next_attempt", null);
                    docs.updateSystemFields(PosInvoiceHook.DOCTYPE, waiting.name(), waiting.version(), left);
                }
                return null;
            });
            return;
        }
        OffsetDateTime now = clock.now().toOffsetDateTime();
        String release = release(provider.get());
        List<Document> due = new ArrayList<>(database(() -> mine(waiting(List.of(PosInvoiceHook.PENDING, PosInvoiceHook.NO_PROVIDER, PosInvoiceHook.ISSUING,
                PosInvoiceHook.REFUSED, PosInvoiceHook.UNCLEAR)), now)));
        due.removeIf(RetailInvoiceJob::onlyAPerson);
        // Another release may accept what one has refused.
        due.removeIf(d -> PosInvoiceHook.REFUSED.equals(d.getString("status")) ? release.equals(d.getString("provider")) : next(d).isAfter(now));
        if (due.isEmpty()) return;
        Desk desk;
        try {
            desk = new Desk(provider.get(), provider.get().target().destination());
        } catch (PluginException e) {
            allWait(due, e.localized());
            return;
        }
        due.removeIf(d -> elsewhere(d, desk));
        due.sort(Comparator.comparing(RetailInvoiceJob::next));   // whoever waits longest; one that failed goes to the back
        work(due, desk);
    }

    /** Nobody can be asked at the moment. That is written down once, and they are all due again in the next run. */
    private void allWait(List<Document> due, Message why) {
        Map<String, Object> reason = because(why);
        long started = System.nanoTime();
        for (Document d : due) {
            if (System.nanoTime() - started > LONGEST_RUN.toNanos()) return;
            boolean stays = List.of(PosInvoiceHook.REFUSED, PosInvoiceHook.UNCLEAR).contains(d.getString("status"));
            if (stays || !tooLong(d) && PosInvoiceHook.PENDING.equals(d.getString("status")) && reason.get("reason_code").equals(d.getString("reason_code"))) continue;
            Map<String, Object> waits = new LinkedHashMap<>(reason);
            waits.put("status", PosInvoiceHook.PENDING);
            write(d, waits);
        }
    }

    /**
     * Whether an earlier call for this invoice went to another app, account or environment, where one may exist. It is then
     * marked for a person once nobody can be working on it any more, and taken up again by itself as soon as this pod asks there again.
     */
    private boolean elsewhere(Document d, Desk desk) {
        if (PosInvoiceHook.attempts(d) == 0) return false;
        String former = text(d.get("provider"));
        String place = text(d.get("sent_to"));
        boolean sameApp = former.startsWith(desk.provider().app() + "@");
        if (sameApp && place.equals(text(desk.to().id()))) return false;
        if (!PosInvoiceHook.UNCLEAR.equals(d.getString("status")) && !mayBeWorkedOn(d)) {
            Message why = sameApp ? Message.of("pos.invoice.other-account", "former", place, "current", desk.to().id())
                    : Message.of("pos.invoice.other-provider", "former", former, "current", desk.release());
            Map<String, Object> marked = because(why, "status", PosInvoiceHook.UNCLEAR, "next_attempt", null);
            write(d, marked);
        }
        return true;
    }

    /** The next attempt was set by the last call, to some minutes after it. The service may still be working on that one. */
    private boolean mayBeWorkedOn(Document asked) { return next(asked).isAfter(clock.now().minus(LONGEST_UNASKED).toOffsetDateTime()); }

    /** Refused after an earlier request may have made one. To ask again would send again. */
    private static boolean onlyAPerson(Document d) { return PosInvoiceHook.UNCLEAR.equals(d.getString("status")) && PosInvoiceHook.attempts(d) == 0; }

    private boolean tooLong(Document seen) {
        return PosInvoiceHook.attempts(seen) > 0 && !Pos.blank(seen.get("first_asked"))
                && OffsetDateTime.parse(seen.getString("first_asked")).plus(LONGEST_WORK).isBefore(clock.now().toOffsetDateTime());
    }

    private static <T> T database(Supplier<T> step) {
        DATABASE.acquireUninterruptibly();
        try {
            return step.get();
        } finally {
            DATABASE.release();
        }
    }

    private Optional<Document> write(Document seen, Map<String, Object> values) {
        if (PosInvoiceHook.PENDING.equals(values.get("status")) && tooLong(seen)) {
            values.putAll(because(Message.of("pos.invoice.too-long", "cause", values.get("reason")), "status", PosInvoiceHook.UNCLEAR));
        }
        return database(() -> docs.updateSystemFields(PosInvoiceHook.DOCTYPE, seen.name(), seen.version(), values));
    }

    List<Document> waiting(List<String> statuses) {
        return docs.findTogether(statuses.stream().map(s -> new Selection(PosInvoiceHook.DOCTYPE, Map.of("status", s), READ, MOST_WAITING)).toList())
                .stream().flatMap(List::stream).toList();
    }

    private List<Document> mine(List<Document> due, OffsetDateTime now) {
        List<String> pods = releases.livePods();
        int me = Math.max(0, pods.indexOf(releases.pod()));
        return due.stream().filter(d -> Math.floorMod(d.name().hashCode(), pods.size()) == me || next(d).isBefore(now.minus(STEAL_AFTER))).toList();
    }

    private void work(List<Document> due, Desk desk) {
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
                        TenantContext.run(current, () -> RequestLocale.run(locale, null, () -> follow(seen, desk, unreachable)));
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

    private void follow(Document listed, Desk desk, AtomicBoolean unreachable) {
        // With all its fields, and what is known of the calls before.
        Document seen = database(() -> docs.get(PosInvoiceHook.DOCTYPE, listed.name())).orElseThrow();
        if (seen.version() != listed.version()) return;
        Request request;
        try {
            request = database(() -> prepare(seen, desk));
        } catch (NotHere e) {
            Map<String, Object> refused = refused(seen, e.localized());
            refused.put("provider", desk.release());
            write(seen, refused);
            return;
        } catch (NotYet e) {
            write(seen, notAsked(seen, e.localized()));
            return;
        } catch (RuntimeException e) {
            LOG.warnf(e, "invoice of receipt %s", seen.name());
            write(seen, notAsked(seen, Message.of("pos.invoice.not-prepared", "cause", Message.of(e))));
            return;
        }
        // Where the call goes is written down before it is made: its answer may never come.
        boolean unclear = PosInvoiceHook.UNCLEAR.equals(seen.getString("status"));   // what a person has to do stays readable
        Document claimed = write(seen, fields("status", PosInvoiceHook.ISSUING, "reason", unclear ? seen.get("reason") : null, "reason_code", unclear ? seen.get("reason_code") : null, "provider", desk.release(), "sent_to", desk.to().id(),
                "environment", desk.environment(), "attempts", PosInvoiceHook.attempts(seen) + 1, "asked_at", in(Duration.ZERO),
                "first_asked", PosInvoiceHook.attempts(seen) == 0 ? in(Duration.ZERO) : seen.get("first_asked"), "next_attempt", in(CLAIM))).orElse(null);
        if (claimed == null) return;   // another pod or a person was faster
        Map<String, Object> result;
        boolean issued = false;
        try {
            Invoice answer = ask(request, seen, desk.provider().target());
            issued = answer.status() == Status.ISSUED;
            result = issued ? issued(answer, desk) : unfinished(answer, seen, desk);
        } catch (PluginException e) {
            result = failed(e, seen);
            if ("open".equals(e.reason())) unreachable.set(true);
        } catch (RuntimeException e) {
            LOG.warnf(e, "invoice of receipt %s", claimed.name());
            result = later(seen, pause(seen), Message.of("pos.invoice.not-prepared", "cause", Message.of(e)));
        }
        if (write(claimed, result).isEmpty()) {
            LOG.infof("invoice of receipt %s: the claim ran out before the answer came; whoever took over gets the same answer", claimed.name());
            return;
        }
        if (issued) database(() -> { wakeNext(claimed); return null; });
    }

    private Map<String, Object> unfinished(Invoice answer, Document seen, Desk desk) {
        boolean unclear = answer.status() == Status.UNCLEAR;
        Map<String, Object> waits = because(Message.of(unclear ? "pos.invoice.unclear" : "pos.invoice.processing", "provider", desk.release()),
                "status", unclear ? PosInvoiceHook.UNCLEAR : PosInvoiceHook.PENDING, "next_attempt", in(unclear ? LONGEST_PAUSE : pause(seen)));
        if (answer.remark() != null) waits.putAll(remark(answer.remark()));
        else if (unclear) keepReason(waits, seen);
        waits.put("tracking", answer.tracking());
        waits.put("asked_at", null);
        return waits;
    }

    /** Nothing was sent, so what is known of the calls before stays as it was. */
    private Map<String, Object> notAsked(Document seen, Message why) {
        Map<String, Object> waits = later(seen, WAIT, why);
        waits.put("attempts", PosInvoiceHook.attempts(seen));
        for (String known : List.of("asked_at", "first_asked", "sent_to", "environment")) waits.put(known, seen.get(known));
        return waits;
    }

    private Map<String, Object> failed(PluginException e, Document seen) {
        return switch (e.reason()) {
            case "refused" -> refused(seen, e.localized());
            // The plugin was not called, or says that it sent nothing.
            case "open", "rejected", "later" -> notAsked(seen, e.localized());
            default -> later(seen, pause(seen), e.localized());
        };
    }

    /** This request made no invoice. One before it may have, when nobody knows its end or a person had it sent again. */
    private Map<String, Object> refused(Document seen, Message why) {
        boolean mayExist = Pos.yes(seen.get("may_exist")) || !Pos.blank(seen.get("asked_at"));
        Map<String, Object> out = mayExist ? because(Message.of("pos.invoice.resend-refused", "cause", why)) : because(why);
        out.putAll(fields("status", mayExist ? PosInvoiceHook.UNCLEAR : PosInvoiceHook.REFUSED, "may_exist", mayExist, "attempts", 0));
        for (String known : List.of("tracking", "asked_at", "first_asked", "sent_to", "environment")) out.put(known, null);
        return out;
    }

    /** Reads all that a call needs. As long as this lasts nobody has been asked. */
    private Request prepare(Document invoice, Desk desk) {
        Seller seller = receipts.seller().orElseThrow(() -> new NotYet(Message.of("pos.invoice.no-company")));
        Document sale = docs.get(Pos.SALE, invoice.getString("receipt")).orElseThrow();
        Original original = null;
        Document buyer = invoice;
        if (PosSaleHook.isReturn(sale)) {
            buyer = issuedBefore(invoice, desk);
            original = new Original(buyer.name(), buyer.getString("receipt_number"), invoice(buyer), Pos.number(invoice.get("correction")).intValueExact());
        }
        return new Request(receipts.of(sale, invoice, buyer, seller, desk.to().id()), original);
    }

    /** @param seen the invoice before it was claimed for this call, with what is known of the calls before */
    private static Invoice ask(Request r, Document seen, RetailInvoiceProvider provider) {
        Invoice answer;
        if (PosInvoiceHook.attempts(seen) > 0) answer = provider.resume(r.receipt(), r.original(), earlier(seen));
        else answer = r.original() == null ? provider.issue(r.receipt()) : provider.correct(r.receipt(), r.original());
        requireComplete(answer);
        return answer;
    }

    private static Earlier earlier(Document seen) {
        String unanswered = seen.getString("asked_at");
        return new Earlier(Pos.blank(seen.get("tracking")) ? null : seen.getString("tracking"), Pos.blank(unanswered) ? null : OffsetDateTime.parse(unanswered));
    }

    /** The invoice of the sale that a return belongs to, once it and all corrections before this one are issued. */
    private Document issuedBefore(Document invoice, Desk desk) {
        String original = invoice.getString("original");
        Document first = docs.get(PosInvoiceHook.DOCTYPE, original).orElseThrow(() -> new NotYet(Message.of("pos.invoice.original-missing", "original", original)));
        // The provider does not know the invoice that a person made elsewhere, so it cannot correct it either.
        if (Pos.yes(first.get("recorded"))) throw new NotHere(Message.of("pos.invoice.original-recorded", "receipt", first.getString("receipt_number")));
        requireIssued(first, desk);
        int correction = Pos.number(invoice.get("correction")).intValueExact();
        if (correction > 1) requireIssued(correction(original, correction - 1).orElseThrow(), desk);
        return first;
    }

    private static void requireIssued(Document earlier, Desk desk) {
        String receipt = earlier.getString("receipt_number");
        if (!List.of(PosInvoiceHook.ISSUED, PosInvoiceHook.ISSUED_AS_TEST).contains(earlier.getString("status"))) throw new NotYet(Message.of("pos.invoice.waits-for", "receipt", receipt));
        // A real invoice cannot correct one that counts for nothing, nor the other way round.
        if (!desk.environment().equals(earlier.getString("environment"))) {
            throw new NotYet(Message.of(desk.to().test() ? "pos.invoice.original-is-real" : "pos.invoice.original-is-test", "receipt", receipt));
        }
    }

    /** Looked up by the original, which few invoices share and which has an index; the number has none. */
    Optional<Document> correction(String original, int number) {
        return docs.findTogether(List.of(new Selection(PosInvoiceHook.DOCTYPE, Map.of("original", original), CORRECTION, PosInvoiceHook.MOST_CORRECTIONS))).getFirst().stream()
                .filter(d -> Pos.number(d.get("correction")).intValueExact() == number).findFirst();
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
        if (answer != null && (answer.status() == Status.PROCESSING || answer.status() == Status.UNCLEAR)) return;
        if (answer == null || answer.status() == null || Pos.blank(answer.number()) || answer.issuedAt() == null) {
            throw new LocalizedException(502, Message.of("pos.invoice.answer-incomplete"));
        }
    }

    private Map<String, Object> issued(Invoice answer, Desk desk) {
        boolean test = desk.to().test();
        Map<String, Object> done = fields("status", test ? PosInvoiceHook.ISSUED_AS_TEST : PosInvoiceHook.ISSUED, "open", test, "to_check", answer.remark() != null, "next_attempt", null,
                "tracking", null, "asked_at", null, "first_asked", null, "may_exist", false, "series", answer.series(), "number", answer.number(), "authority_code", answer.authorityCode(), "lookup_code", answer.lookupCode(),
                "issued_at", Pos.text(answer.issuedAt().toZonedDateTime()));
        done.putAll(test && answer.remark() == null ? because(Message.of("pos.invoice.only-test")) : remark(answer.remark()));
        return done;
    }

    private static Invoice invoice(Document d) {
        return new Invoice(Status.ISSUED, d.getString("series"), d.getString("number"), d.getString("authority_code"), d.getString("lookup_code"),
                OffsetDateTime.parse(d.getString("issued_at")));
    }

    /** One that a person has to look at stays so whatever comes of asking about it. */
    private Map<String, Object> later(Document seen, Duration pause, Message why) {
        boolean unclear = PosInvoiceHook.UNCLEAR.equals(seen.getString("status"));
        Map<String, Object> waits = because(why, "status", unclear ? PosInvoiceHook.UNCLEAR : PosInvoiceHook.PENDING, "next_attempt", in(pause));
        if (unclear) keepReason(waits, seen);
        return waits;
    }

    private static void keepReason(Map<String, Object> waits, Document seen) {
        if (!Pos.blank(seen.get("reason_code"))) for (String field : List.of("reason", "reason_code")) waits.put(field, seen.get(field));
    }

    /** Twice as long after every call that led to nothing. */
    private static Duration pause(Document seen) {
        Duration pause = FIRST_PAUSE.multipliedBy(1L << Math.min(PosInvoiceHook.attempts(seen), 10));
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

    private static String text(Object value) { return Pos.blank(value) ? "" : value.toString(); }

    private static OffsetDateTime next(Document d) { return Pos.blank(d.get("next_attempt")) ? OffsetDateTime.MIN : OffsetDateTime.parse(d.getString("next_attempt")); }

    private static String release(Releases.Bound<?> provider) { return provider.app() + "@" + provider.version(); }

    /** Name, value, name, value; a value may be null, which empties the field. */
    private static Map<String, Object> fields(Object... namesAndValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) out.put((String) namesAndValues[i], namesAndValues[i + 1]);
        return out;
    }
}
