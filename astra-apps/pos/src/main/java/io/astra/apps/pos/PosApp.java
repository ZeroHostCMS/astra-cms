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
                "META-INF/astra/doctypes/pos-register.doctype.yaml",
                "META-INF/astra/doctypes/pos-shift.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-line.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-payment.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-cost.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-cost-row.doctype.yaml",
                "META-INF/astra/doctypes/pos-sale-gap.doctype.yaml");
    }
}
