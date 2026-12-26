package io.astra.apps.stock;

import io.astra.spi.app.AstraApp;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;

/** Astra ERP stock: recipes and the documents that move stock. It uses the DocTypes of ERP core by name. */
@ApplicationScoped
public class ErpStockApp implements AstraApp {

    @Override
    public String id() { return "io.astra.stock"; }

    @Override
    public String version() { return "0.1.0"; }

    @Override
    public List<String> doctypeResources() {
        return List.of(
                "META-INF/astra/doctypes/inventory-accounts.doctype.yaml",
                "META-INF/astra/doctypes/recipe.doctype.yaml",
                "META-INF/astra/doctypes/recipe-ingredient.doctype.yaml",
                "META-INF/astra/doctypes/stock-count.doctype.yaml",
                "META-INF/astra/doctypes/stock-count-line.doctype.yaml",
                "META-INF/astra/doctypes/stock-entry.doctype.yaml",
                "META-INF/astra/doctypes/stock-entry-line.doctype.yaml",
                "META-INF/astra/doctypes/stock-reason.doctype.yaml",
                "META-INF/astra/doctypes/warehouse-account.doctype.yaml");
    }
}
