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
                "META-INF/astra/doctypes/customer.doctype.yaml");
    }
}
