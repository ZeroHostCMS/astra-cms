package io.astra.apps.erp;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * What is taxable has a rate, a percentage from 0 to 100. What is exempt has none: a rate of 0 is a tax of its own on an
 * invoice, so the two are never mixed up.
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
        BigDecimal rate = Masters.number(category.get("rate_percent"));
        if ("Exempt".equals(category.getString("treatment"))) {
            if (category.get("rate_percent") != null) errors.add(Message.of("erp.tax.exempt-has-rate", "field", "rate_percent"));
        } else if (rate == null || rate.signum() < 0 || rate.compareTo(WHOLE) > 0) {
            errors.add(Message.of("erp.tax.rate-out-of-range", "field", "rate_percent", "value", Masters.blank(category.get("rate_percent")) ? "" : category.get("rate_percent")));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }
}
