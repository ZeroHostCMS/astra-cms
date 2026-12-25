package io.astra.apps.erp;

import io.astra.spi.app.AstraApp;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;

/** Astra ERP core: the master data that the business apps share. Other apps link to its DocTypes by name. */
@ApplicationScoped
public class ErpCoreApp implements AstraApp {

    @Override
    public String id() { return "io.astra.erp"; }

    @Override
    public String version() { return "0.1.0"; }

    @Override
    public List<String> doctypeResources() {
        return List.of(
                "META-INF/astra/doctypes/account.doctype.yaml",
                "META-INF/astra/doctypes/company.doctype.yaml",
                "META-INF/astra/doctypes/customer.doctype.yaml",
                "META-INF/astra/doctypes/item.doctype.yaml",
                "META-INF/astra/doctypes/item-group.doctype.yaml",
                "META-INF/astra/doctypes/item-unit.doctype.yaml",
                "META-INF/astra/doctypes/store.doctype.yaml",
                "META-INF/astra/doctypes/tax-category.doctype.yaml",
                "META-INF/astra/doctypes/tax-category-rate.doctype.yaml",
                "META-INF/astra/doctypes/uom.doctype.yaml",
                "META-INF/astra/doctypes/warehouse.doctype.yaml");
    }
}
