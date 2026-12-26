package io.astra.apps.erp;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What is taxable has a rate, a percentage from 0 to 100. What is exempt has none: a rate of 0 is a tax of its own on an
 * invoice, so the two are never mixed up.
 *
 * <p>{@code rate_percent} applies until the first of the {@code later_rates} starts, and each of those until the next. So a
 * new rate is entered before its day, and an old one stays readable after it.
 */
@ApplicationScoped
public class TaxCategoryHook implements DocLifecycleHook {

    private static final BigDecimal WHOLE = BigDecimal.valueOf(100);

    @Override
    public String doctype() { return "TaxCategory"; }

    @Override
    public void beforeSave(Document category) {
        List<Message> errors = new ArrayList<>();
        Masters.requireSameCode(category, errors);
        List<Document.Row> later = category.rows("later_rates");
        if ("Exempt".equals(category.getString("treatment"))) {
            if (category.get("rate_percent") != null) errors.add(Message.of("erp.tax.exempt-has-rate", "field", "rate_percent"));
            if (!later.isEmpty()) errors.add(Message.of("erp.tax.exempt-has-rate", "field", "later_rates"));
        } else {
            checkRate("rate_percent", category.get("rate_percent"), errors);
            Set<String> days = new HashSet<>();
            for (int i = 0; i < later.size(); i++) {
                String at = "later_rates[" + i + "].";
                checkRate(at + "rate_percent", later.get(i).get("rate_percent"), errors);
                String day = later.get(i).getString("first_day");
                if (!isDay(day)) {   // the kernel takes any text for a date, and one that is none would stop every till that reads it
                    errors.add(Message.of("erp.tax.day-invalid", "field", at + "first_day", "value", day == null ? "" : day));
                } else if (!days.add(day)) {
                    errors.add(Message.of("erp.tax.day-repeated", "field", at + "first_day", "value", day));
                }
            }
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        if (!later.isEmpty()) {   // by day, whatever order they were entered in; days as text sort like days
            category.set("later_rates", later.stream().sorted(Comparator.comparing((Document.Row row) -> row.getString("first_day"))).map(Document.Row::data).toList());
        }
    }

    /** Exactly {@code yyyy-MM-dd}, a day of the calendar: price books compare days as text. */
    private static boolean isDay(String text) {
        try {
            return text != null && text.length() == 10 && LocalDate.parse(text).toString().equals(text);
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static void checkRate(String field, Object value, List<Message> errors) {
        BigDecimal rate = Masters.number(value);
        if (rate == null || rate.signum() < 0 || rate.compareTo(WHOLE) > 0) {
            errors.add(Message.of("erp.tax.rate-out-of-range", "field", field, "value", Masters.blank(value) ? "" : value));
        }
    }
}
