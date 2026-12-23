package io.astra.doctype.ledger;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** Keeps a rate usable: two different currencies, a positive exact number, a real date, one document per pair and day. */
@ApplicationScoped
public class ExchangeRateHook implements DocLifecycleHook {

    private static final BigDecimal MAX = new BigDecimal("1000000000000");

    @Override
    public String doctype() { return ExchangeRateService.DOCTYPE; }

    @Override
    public void beforeSave(Document doc) {
        List<Message> errors = new ArrayList<>();
        String from = doc.getString("from_currency");
        String to = doc.getString("to_currency");
        if (from.equals(to)) errors.add(Message.of("money.rate.same-currency", "currency", from));
        BigDecimal rate = number(doc.getString("rate"));
        if (rate == null || rate.signum() <= 0 || rate.compareTo(MAX) > 0 || rate.stripTrailingZeros().scale() > ExchangeRateService.SCALE) {
            errors.add(Message.of("money.rate.invalid", "field", "rate", "value", doc.getString("rate"), "digits", ExchangeRateService.SCALE));
        }
        String date = doc.getString("effective_date").trim();
        try {
            date = LocalDate.parse(date).toString();
        } catch (DateTimeException e) {
            errors.add(Message.of("money.rate.date", "field", "effective_date", "value", date));
        }
        String key = from + "-" + to + "-" + date;
        if (doc.name() != null && !doc.name().equals(key)) errors.add(Message.of("money.rate.fixed", "name", doc.name()));
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        doc.set("rate", rate.toPlainString()).set("effective_date", date).set("rate_key", key);
    }

    private static BigDecimal number(String v) {
        try {
            return new BigDecimal(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
