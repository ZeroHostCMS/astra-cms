package io.astra.apps.pos;

import io.astra.spi.app.AstraApp;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;

/** Astra POS: shifts, sales, returns and promotions. It uses the DocTypes of ERP core and ERP stock by name. */
@ApplicationScoped
public class PosApp implements AstraApp {

    @Override
    public String id() { return "io.astra.pos"; }

    @Override
    public String version() { return "0.1.0"; }

    @Override
    public List<String> doctypeResources() {
        return List.of(
                "META-INF/astra/doctypes/pos-accounts.doctype.yaml",
                "META-INF/astra/doctypes/pos-store-limit.doctype.yaml",
                "META-INF/astra/doctypes/pos-bank-account.doctype.yaml",
                "META-INF/astra/doctypes/pos-bank-account-change.doctype.yaml",
                "META-INF/astra/doctypes/pos-register.doctype.yaml",
                "META-INF/astra/doctypes/pos-shift.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-line.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-payment.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-cost.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-cost-row.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-gap.doctype.yaml",
                "META-INF/astra/doctypes/menu-target.doctype.yaml",
                "META-INF/astra/doctypes/modifier-effect.doctype.yaml",
                "META-INF/astra/doctypes/modifier-group.doctype.yaml",
                "META-INF/astra/doctypes/modifier-option.doctype.yaml",
                "META-INF/astra/doctypes/pos-combo-part.doctype.yaml",
                "META-INF/astra/doctypes/pos-price-book.doctype.yaml",
                "META-INF/astra/doctypes/pos-promotion.doctype.yaml",
                "META-INF/astra/doctypes/pos-promotion-store.doctype.yaml",
                "META-INF/astra/doctypes/pos-invoice.doctype.yaml",
                "META-INF/astra/doctypes/pos-invoice-release.doctype.yaml",
                "META-INF/astra/doctypes/pos-invoice-date.doctype.yaml",
                "META-INF/astra/doctypes/pos-shift-review.doctype.yaml");
    }
}
