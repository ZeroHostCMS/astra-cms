package io.astra.apps.erp;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** A rate is a percentage, from 0 to 100. */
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
        if (rate == null || rate.signum() < 0 || rate.compareTo(WHOLE) > 0) {
            errors.add(Message.of("erp.tax.rate-out-of-range", "field", "rate_percent", "value", category.get("rate_percent")));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }
}
