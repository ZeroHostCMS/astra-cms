package vn.sepay.einvoice;

import io.astra.spi.app.AstraPlugin;
import io.astra.spi.app.PluginContext;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.i18n.RetryLaterException;
import io.astra.spi.integration.PartnerHttp;
import io.astra.spi.integration.RetailInvoiceProvider;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Invoices through SePay eInvoice, as its public documentation describes the service. No accountant has confirmed that they
 * are what the law asks of a shop.
 *
 * <p><b>One invoice for a receipt.</b> The receipt ID is SePay's {@code reference_code}. SePay accepts a request and works
 * on it in the background for up to {@link #LONGEST_WORK}; in that time it may not find the invoice under its reference yet,
 * and a second request would run beside the first. So a request whose answer was lost is only repeated when that time is over
 * and SePay still knows nothing. When SePay itself does not know whether an invoice was made, nothing is ever sent again.
 *
 * <p>An invoice counts as issued when the tax authority has accepted it. Before that a return cannot adjust it either.
 */
public class SepayEInvoice implements RetailInvoiceProvider, AstraPlugin {

    static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    /** SePay settles every request within two hours; the rest is for clocks that differ. */
    static final Duration LONGEST_WORK = Duration.ofMinutes(130);

    /** What {@link Invoice#tracking} starts with: SePay is working on the request that follows. */
    private static final String REQUEST = "request:";
    /** A request was sent at the time that follows, and nobody knows whether it arrived. */
    private static final String LOST = "lost:";
    /** An invoice exists or may exist, and is only looked up from now on. */
    private static final String LOOK_UP = "look-up";

    private static final int MOST_DECIMALS = 2;
    private static final Set<String> RATES = Set.of("0", "5", "8", "10");
    /** To be confirmed by an accountant: a line without a rate counts as not taxable. */
    private static final int NOT_TAXABLE = -2;

    /** Errors that come with a 500 and stay until somebody has settled them with SePay. */
    private static final String QUOTA = "QUOTA_HAS_BEEN_USERD_UP";
    private static final Set<String> ACCOUNT_ERRORS = Set.of("REGISTRATION_NOT_COMPLETE", "BILLING_IS_UNPAID", "EINVOICE_ACCOUNT_NOT_FOUND");
    private static final String EXISTS = "EINVOICE_DOCUMENT_EXISTED";
    private static final String BAD_ORIGINAL = "INVALID_ORIGIN_INVOICE";

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter YEAR = DateTimeFormatter.ofPattern("yy");

    private final Map<SepayAccess.Login, SepayAccess> accesses = new ConcurrentHashMap<>();
    private final Clock clock;
    private Supplier<Map<String, String>> settings;
    private PartnerHttp http;
    private Map<String, String> config;
    private Messages messages;

    public SepayEInvoice() { this(Clock.systemUTC()); }

    SepayEInvoice(Clock clock) { this.clock = clock; }

    @Override
    public void start(PluginContext context) {
        this.settings = context::settings;   // those of the tenant of each call
        this.http = context.http();
        this.config = context.config();
        this.messages = context.messages();
    }

    @Override
    public String country() { return "VN"; }

    @Override
    public Invoice issue(Receipt sale) { return first(sale, null); }

    @Override
    public Invoice correct(Receipt givenBack, Original original) { return first(givenBack, original); }

    @Override
    public Invoice resume(Receipt receipt, Original original, Earlier earlier) {
        SepayAccess sepay = access(receipt);
        String tracking = earlier.tracking() == null ? "" : earlier.tracking();
        if (tracking.startsWith(REQUEST)) return follow(sepay, receipt, tracking.substring(REQUEST.length()));
        if (tracking.equals(LOOK_UP)) {
            Object found = sepay.invoice(receipt.id());
            return found != null ? found(found, receipt) : Invoice.processing(LOOK_UP, say("unconfirmed", "reference", receipt.id()));
        }
        OffsetDateTime sent = tracking.startsWith(LOST) ? OffsetDateTime.parse(tracking.substring(LOST.length())) : null;
        if (earlier.unanswered() != null && (sent == null || earlier.unanswered().isAfter(sent))) sent = earlier.unanswered();
        if (sent == null) return first(receipt, original);
        Object found = sepay.invoice(receipt.id());
        if (found != null) return found(found, receipt);
        if (now().isBefore(sent.plus(LONGEST_WORK))) return lost(sent);
        return send(sepay, receipt, original);
    }

    /** Nothing is known to have been sent. Looking first costs little and finds what somebody else has made. */
    private Invoice first(Receipt receipt, Original original) {
        SepayAccess sepay = access(receipt);
        sepay.requireUnblocked();
        Object found = sepay.invoice(receipt.id());
        return found != null ? found(found, receipt) : send(sepay, receipt, original);
    }

    private Invoice lost(OffsetDateTime sent) {
        return Invoice.processing(LOST + sent, say("lost", "until", sent.plus(LONGEST_WORK).atZoneSameInstant(VIETNAM).format(TIME)));
    }

    // --- Sending ---

    private Invoice send(SepayAccess sepay, Receipt receipt, Original original) {
        sepay.requireUnblocked();
        Map<String, Object> body = original == null ? invoice(sepay, receipt) : adjustment(sepay, receipt, original);
        // From here on a failure without an answer leaves open whether SePay has the request.
        SepayAccess.Answer answer = sepay.send(original == null ? "/v1/invoices/create" : "/v1/invoices/adjust", Json.write(body));
        String request = Json.text(answer.body(), "data", "tracking_code");
        if (answer.ok() && request != null) return Invoice.processing(REQUEST + request, null);
        String code = answer.code();
        if (EXISTS.equals(code)) {
            Object found = sepay.invoice(receipt.id());
            return found != null ? found(found, receipt) : lost(now());
        }
        if (BAD_ORIGINAL.equals(code) && original != null) requireAccepted(sepay, original);
        if (answer.status() == 429) throw later("busy");
        // Not a matter of this receipt, and an error in the answer itself says that no invoice was made.
        if (QUOTA.equals(code)) throw sepay.block(later("quota"));
        if (ACCOUNT_ERRORS.contains(code)) throw sepay.block(later("account-blocked", "code", code, "cause", answer.message()));
        if (answer.status() >= 400 && answer.status() < 500 && answer.status() != 408) {
            sepay.forget();   // the symbol or the store may have changed since they were read
            throw new InvalidArgumentException(Message.of("retail-einvoice-sepay.refused", "code", code == null ? "HTTP " + answer.status() : code, "cause", answer.message()));
        }
        throw new LocalizedException(502, Message.of("retail-einvoice-sepay.failed", "status", answer.status(), "code", code == null ? "-" : code));
    }

    /** SePay refuses to adjust what the tax authority has not accepted yet; that passes. */
    private void requireAccepted(SepayAccess sepay, Original original) {
        Object first = sepay.invoice(original.receipt());
        if (first != null && "issued".equals(Json.text(first, "status")) && !accepted(first)) throw later("original-not-accepted", "receipt", original.number());
    }

    private Map<String, Object> invoice(SepayAccess sepay, Receipt r) {
        String date = date(r);   // before the symbol: a year that is over has none any more
        SepayAccess.Account account = sepay.account();
        String form = r.taxMethod() == TaxMethod.DIRECT ? "2" : "1";
        return Json.object("template_code", form, "invoice_series", account.series(form, issueDay(r).format(YEAR)), "issued_date", date, "currency", "VND",
                "provider_account_id", account.id(), "seller_store_xid", r.trial() ? null : account.store(r.store().code()), "reference_code", r.id(), "payment_method", paidBy(r),
                "is_draft", false, "buyer", buyer(r.buyer()), "items", items(r, 1), "total_amount", r.total());
    }

    private Map<String, Object> adjustment(SepayAccess sepay, Receipt r, Original o) {
        String note = config.getOrDefault("returned", "{receipt} {series} {number} {date}").replace("{receipt}", r.number()).replace("{series}", String.valueOf(o.invoice().series()))
                .replace("{number}", o.invoice().number()).replace("{date}", o.invoice().issuedAt().atZoneSameInstant(VIETNAM).format(DAY));
        // Without a buyer SePay takes the one of the original.
        return Json.object("provider_account_id", sepay.account().id(), "original_invoice_reference_code", o.receipt(), "adjustment_type", "decrease", "issued_date", date(r),
                "reference_code", r.id(), "payment_method", paidBy(r), "is_draft", false, "items", items(r, -1), "notes", note.length() > 255 ? note.substring(0, 255) : note,
                "total_amount", -r.total());
    }

    private String date(Receipt r) {
        if (!"VND".equals(r.currency())) throw refused("currency-not-vnd", "currency", r.currency());
        LocalDate day = issueDay(r);
        LocalDate today = LocalDate.ofInstant(clock.instant(), VIETNAM);
        if (day.isAfter(today)) throw later("not-yet-that-day", "date", day.format(DAY));
        // SePay takes today's date only. Another date than that of the sale is not for a program to decide.
        if (day.isBefore(today)) throw refused("another-day", "date", day.format(DAY));
        return (day.equals(soldOn(r)) ? r.time().atZoneSameInstant(VIETNAM) : now().toZonedDateTime()).format(TIME);
    }

    private static LocalDate soldOn(Receipt r) { return r.time().atZoneSameInstant(VIETNAM).toLocalDate(); }

    private static LocalDate issueDay(Receipt r) { return r.invoiceDate() != null ? r.invoiceDate() : soldOn(r); }

    private static String paidBy(Receipt r) {
        List<String> methods = r.payments().stream().map(Payment::method).distinct().sorted().toList();
        if (methods.equals(List.of("Cash"))) return "TM";
        if (methods.equals(List.of("VietQR"))) return "CK";
        return methods.equals(List.of("Cash", "VietQR")) ? "TM/CK" : "KHAC";
    }

    private Map<String, Object> buyer(Buyer b) {
        if (b == null) return Json.object("type", "personal", "name", config.get("consumer"));
        boolean business = b.taxCode() != null && b.taxCode().length() != 12;   // 12 digits are the number of a person
        return Json.object("type", business ? "company" : "personal", "name", b.name() == null ? config.get("consumer") : b.name(), "legal_name", business ? b.name() : null,
                "tax_code", b.taxCode(), "address", b.address(), "email", b.email());
    }

    /**
     * Lines whose tax and total are those of the receipt to the dong. SePay has no field for the amount of a new line before
     * tax and works it out from price, quantity and discount, so the price has enough decimals to arrive at that amount.
     *
     * @param sign -1 for what goes back
     */
    private static List<Object> items(Receipt r, int sign) {
        List<Object> items = new ArrayList<>();
        long total = 0;
        long tax = 0;
        for (Line l : r.lines()) {
            BigDecimal quantity = l.quantity().stripTrailingZeros();
            if (quantity.scale() > MOST_DECIMALS) throw refused("quantity-too-fine", "item", l.item(), "quantity", quantity.toPlainString(), "max", MOST_DECIMALS);
            Object rate = null;
            BigDecimal discount = BigDecimal.valueOf(l.discount());
            if (r.taxMethod() == TaxMethod.DEDUCTION) {
                rate = NOT_TAXABLE;
                if (l.taxRate() != null) {
                    BigDecimal percent = l.taxRate().stripTrailingZeros();
                    if (!RATES.contains(percent.toPlainString())) throw refused("rate-unknown", "item", l.item(), "rate", percent.toPlainString());
                    rate = percent;
                    discount = discount.multiply(BigDecimal.valueOf(100)).divide(percent.add(BigDecimal.valueOf(100)), 0, RoundingMode.HALF_UP);
                }
            }
            long net = l.net() - l.tax();
            BigDecimal price = BigDecimal.valueOf(net).add(discount).divide(quantity, 8, RoundingMode.HALF_UP).stripTrailingZeros();
            // As SePay works it out. An invoice that differs cannot be taken back, so it is not asked for.
            if (price.multiply(quantity).subtract(discount).setScale(0, RoundingMode.HALF_UP).longValue() != net) throw refused("not-exact", "receipt", r.number());
            total += l.net();
            tax += l.tax();
            boolean taxed = r.taxMethod() == TaxMethod.DEDUCTION;
            boolean back = sign < 0;
            items.add(Json.object("line_number", items.size() + 1, "line_type", 1, "item_code", l.item(), "item_name", l.description(), "unit", l.unit(),
                    "quantity", quantity, "unit_price", back ? price.negate() : price, "tax_rate", rate,
                    "discount_amount", discount.signum() == 0 ? null : back ? discount.negate() : discount,
                    "sub_amount", back ? (Object) (-net) : null, "tax_amount", taxed ? (Object) (sign * l.tax()) : null, "amount", back ? (Object) (-l.net()) : null));
        }
        if (total != r.total() || tax != r.tax()) throw refused("not-exact", "receipt", r.number());
        return items;
    }

    // --- What became of it ---

    private Invoice follow(SepayAccess sepay, Receipt receipt, String request) {
        Object answer = sepay.request(request);
        String status = Json.text(answer, "status");
        if (answer == null || "Success".equals(status) || "Failed".equals(status)) {
            // Failed does not mean that there is no invoice.
            Object found = sepay.invoice(receipt.id());
            if (found != null) return found(found, receipt);
            if (answer == null) return lost(now());   // SePay does not know its own request any more
            if ("Failed".equals(status)) {
                String cause = String.valueOf(Json.text(answer, "message"));
                if (cause.contains(config.getOrDefault("unconfirmed", "chưa xác nhận"))) return Invoice.processing(LOOK_UP, say("unconfirmed", "reference", receipt.id()));
                sepay.forget();
                throw new InvalidArgumentException(Message.of("retail-einvoice-sepay.refused", "code", status, "cause", cause));
            }
        }
        String retry = Json.text(answer, "retry", "next_retry_at");
        return Invoice.processing(REQUEST + request, retry == null ? null : say("retrying", "time", retry));
    }

    private Invoice found(Object invoice, Receipt receipt) {
        String state = Json.text(invoice, "status");
        String number = Json.text(invoice, "invoice_number");
        if (!"issued".equals(state) || number == null) return Invoice.processing(LOOK_UP, say("not-issued", "status", String.valueOf(state)));
        if (!accepted(invoice)) return Invoice.processing(LOOK_UP, say("not-accepted", "number", number, "status", String.valueOf(Json.text(invoice, "provider_status"))));
        String form = receipt.taxMethod() == TaxMethod.DIRECT ? "2" : "1";
        String series = Json.text(invoice, "invoice_series");
        return new Invoice(Status.ISSUED, series == null || series.startsWith(form) ? series : form + series, number, Json.text(invoice, "tax_authority_code"),
                Json.text(invoice, "pdf_url"), issuedAt(invoice, receipt), null, difference(invoice, receipt));
    }

    /** SePay's examples show answers without either field; there "issued" has to be enough. */
    private static boolean accepted(Object invoice) {
        String state = Json.text(invoice, "provider_status");
        return Json.text(invoice, "tax_authority_code") != null || state == null || state.equals("4");
    }

    /** SePay answers with the day only. The time is the one that was sent, as long as the day is the same. */
    private static OffsetDateTime issuedAt(Object invoice, Receipt receipt) {
        String day = Json.text(invoice, "issued_date");
        try {
            LocalDate date = LocalDate.parse(day == null ? "" : day.substring(0, Math.min(10, day.length())));
            return date.equals(soldOn(receipt)) ? receipt.time() : date.atStartOfDay(VIETNAM).toOffsetDateTime();
        } catch (DateTimeException e) {
            return receipt.time();
        }
    }

    /** SePay adds up what it can and checks little. An invoice that differs from its receipt cannot be taken back, only reported. */
    private Remark difference(Object invoice, Receipt r) {
        boolean same = same(invoice, "total_amount", r.total()) && same(invoice, "tax_amount", r.tax()) && same(invoice, "total_before_tax", r.total() - r.tax());
        return same ? null : say("differs", "invoiced", String.valueOf(Json.text(invoice, "total_amount")), "tax", String.valueOf(Json.text(invoice, "tax_amount")), "total", r.total(), "receipt_tax", r.tax());
    }

    private static boolean same(Object invoice, String field, long amount) {
        String said = Json.text(invoice, field);
        try {
            return said == null || new BigDecimal(said).abs().compareTo(BigDecimal.valueOf(amount)) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // --- Whose account ---

    /** A trial never leaves the sandbox, whatever the shop uses otherwise. */
    private SepayAccess access(Receipt receipt) {
        Map<String, String> mine = settings.get();
        String environment = mine.getOrDefault("environment", "sandbox");
        if (!Set.of("sandbox", "production").contains(environment)) throw later("setting-wrong", "setting", "environment");
        String use = receipt.trial() ? "sandbox" : environment;
        for (String name : List.of("client-id", "client-secret")) {
            if (mine.getOrDefault(use + "-" + name, "").isBlank()) throw later("setting-missing", "setting", use + "-" + name);
        }
        SepayAccess.Login login = new SepayAccess.Login(config.get(use + "-url"), mine.get(use + "-client-id").strip(), mine.get(use + "-client-secret").strip(),
                mine.getOrDefault(use + "-account", "").strip(), mine.getOrDefault(use + "-series", "").strip());
        return accesses.computeIfAbsent(login, l -> new SepayAccess(l, http, clock));
    }

    private OffsetDateTime now() { return OffsetDateTime.ofInstant(clock.instant(), VIETNAM); }

    private Remark say(String code, Object... parameters) {
        String own = "retail-einvoice-sepay." + code;
        return new Remark(own, messages.text(Message.of(own, parameters)));
    }

    static InvalidArgumentException refused(String code, Object... parameters) { return new InvalidArgumentException(Message.of("retail-einvoice-sepay." + code, parameters)); }

    static RetryLaterException later(String code, Object... parameters) { return new RetryLaterException(Message.of("retail-einvoice-sepay." + code, parameters), 30); }
}
