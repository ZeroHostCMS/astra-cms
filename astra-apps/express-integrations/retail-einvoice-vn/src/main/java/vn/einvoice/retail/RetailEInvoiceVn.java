package vn.einvoice.retail;

import io.astra.spi.app.AstraPlugin;
import io.astra.spi.app.PluginContext;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import io.astra.spi.integration.PartnerHttp;
import io.astra.spi.integration.RetailInvoiceProvider;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Invoices for Vietnamese receipts, from the partner sandbox of this repository. It shows how a country plugin is built;
 * no accountant or tax authority has checked it, and what it issues is no invoice.
 *
 * <p>The form follows the tax method: 1 with VAT under deduction, 2 without under the direct method. A return becomes an
 * adjustment of the first invoice, in which quantities and amounts are below zero.
 *
 * <p>The sandbox recognises a repeat by the receipt ID and answers it with the first invoice, so nothing is looked up here.
 */
public class RetailEInvoiceVn implements RetailInvoiceProvider, AstraPlugin {

    /** The sandbox understood the request and will not change its mind. */
    private static final int UNPROCESSABLE = 422;

    /** The code of returned goods in the reasons for an adjustment. */
    private static final int RETURNED = 5;
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter YEAR = DateTimeFormatter.ofPattern("yy");

    private PartnerHttp http;
    private String baseUrl;
    private String letters;
    private String consumer;

    @Override
    public void start(PluginContext context) {
        this.http = context.http();
        this.baseUrl = context.config().getOrDefault("base-url", "http://partner-sandbox:8090");
        this.letters = context.config().getOrDefault("symbol-letters", "AA");
        this.consumer = context.config().getOrDefault("consumer", "");
    }

    @Override
    public String country() { return "VN"; }

    @Override
    public Invoice issue(Receipt sale) { return send("/tax/vn/retail-invoices", body(sale, 1)); }

    @Override
    public Invoice correct(Receipt givenBack, Original original) {
        Map<String, Object> body = body(givenBack, -1);
        body.put("reason", RETURNED);
        body.put("original", object("receipt", original.receipt(), "receipt_number", original.number(), "series", original.invoice().series(),
                "number", original.invoice().number(), "issued_at", original.invoice().issuedAt(), "correction", original.correction()));
        return send("/tax/vn/retail-corrections", body);
    }

    /** Form, C for an invoice with the authority's code, the year of issue, M for a cash register, and the seller's letters. */
    private String series(TaxMethod method) {
        return (method == TaxMethod.DIRECT ? "2" : "1") + "C" + LocalDate.now(VIETNAM).format(YEAR) + "M" + letters;
    }

    /** @param sign -1 for what goes back */
    private Map<String, Object> body(Receipt r, int sign) {
        if (!"VND".equals(r.currency())) throw new InvalidArgumentException(Message.of("retail-einvoice-vn.currency-not-vnd", "currency", r.currency()));
        List<Object> lines = new ArrayList<>();
        for (Line l : r.lines()) {
            lines.add(object("item", l.item(), "description", l.description(), "quantity", l.quantity().multiply(BigDecimal.valueOf(sign)), "unit", l.unit(), "unit_price", l.unitPrice(),
                    "discount", sign * l.discount(), "amount", sign * l.net(), "vat_rate", l.taxRate(), "vat", sign * l.tax()));
        }
        return object("receipt", r.id(), "trial", r.trial(), "receipt_number", r.number(), "time", r.time(), "series", series(r.taxMethod()),
                "tax_method", r.taxMethod().name().toLowerCase(Locale.ROOT),
                "seller", object("name", r.seller().name(), "tax_code", r.seller().taxCode(), "address", r.seller().address()),
                "store", object("code", r.store().code(), "name", r.store().name(), "address", r.store().address()), "register", r.register(),
                "buyer", r.buyer() == null ? object("name", consumer) : object("name", r.buyer().name(), "tax_code", r.buyer().taxCode(), "address", r.buyer().address(), "email", r.buyer().email()),
                "lines", lines, "discount", sign * r.discount(), "total", sign * r.total(), "vat", sign * r.tax(),
                "payments", r.payments().stream().<Object>map(p -> object("method", p.method(), "amount", sign * p.amount())).toList());
    }

    private Invoice send(String path, Map<String, Object> body) {
        PartnerHttp.Response answer = http.postJson(baseUrl + path, json(body));
        if (answer.status() == UNPROCESSABLE) {
            throw new InvalidArgumentException(Message.of("retail-einvoice-vn.refused", "cause", field(answer.body(), "error")));
        }
        if (!answer.ok()) throw new LocalizedException(502, Message.of("retail-einvoice-vn.sandbox-failed", "status", answer.status()));
        String issuedAt = field(answer.body(), "issued_at");
        try {
            return new Invoice(Status.ISSUED, field(answer.body(), "series"), field(answer.body(), "number"), field(answer.body(), "authority_code"),
                    field(answer.body(), "lookup"), OffsetDateTime.parse(issuedAt));
        } catch (DateTimeException e) {
            throw new LocalizedException(502, Message.of("retail-einvoice-vn.answer-incomplete", "field", "issued_at"), e);
        }
    }

    /** Name, value, name, value; the order stays. */
    private static Map<String, Object> object(Object... namesAndValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) out.put((String) namesAndValues[i], namesAndValues[i + 1]);
        return out;
    }

    /** A plugin sees no JSON library. */
    static String json(Object value) {
        return switch (value) {
            case null -> "null";
            case Map<?, ?> fields -> fields.entrySet().stream().map(e -> json(e.getKey()) + ":" + json(e.getValue()))
                    .collect(Collectors.joining(",", "{", "}"));
            case List<?> values -> values.stream().map(RetailEInvoiceVn::json).collect(Collectors.joining(",", "[", "]"));
            case BigDecimal number -> number.toPlainString();
            case Number number -> number.toString();
            case Boolean yes -> yes.toString();
            default -> text(value.toString());
        };
    }

    private static String text(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < ' ') out.append("\\u%04x".formatted((int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    /** A text field of the sandbox's answer, which is flat and holds no escapes. */
    private static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (!m.find()) throw new LocalizedException(502, Message.of("retail-einvoice-vn.answer-incomplete", "field", name));
        return m.group(1);
    }
}
