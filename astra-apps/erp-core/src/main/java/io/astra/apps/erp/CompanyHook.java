package io.astra.apps.erp;

import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * A tenant is one company. Every Company takes the same name, whatever default an overlay gives the field, so the
 * unique key on document names refuses the second one, also when two are created at the same moment.
 */
@ApplicationScoped
public class CompanyHook implements DocLifecycleHook {

    static final String NAME = "company";

    @Override
    public String doctype() { return "Company"; }

    @Override
    public void beforeSave(Document company) {
        company.set("company_id", NAME);
    }
}
