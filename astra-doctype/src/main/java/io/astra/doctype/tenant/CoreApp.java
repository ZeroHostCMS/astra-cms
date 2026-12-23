package io.astra.doctype.tenant;

import io.astra.spi.app.AstraApp;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;

/** The DocTypes of the platform itself, present whichever apps are installed. */
@ApplicationScoped
public class CoreApp implements AstraApp {

    @Override
    public String id() { return "io.astra.core"; }

    @Override
    public String version() { return "0.1.0"; }

    @Override
    public List<String> doctypeResources() {
        return List.of("META-INF/astra/doctypes/tenant-settings.doctype.yaml",
                "META-INF/astra/doctypes/exchange-rate.doctype.yaml");
    }
}
