package io.astra.server;

import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.tenant.TenantContext;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Lets a test stop a sale that has all its locks and is not committed yet. */
@ApplicationScoped
public class SaleGate implements DocLifecycleHook {

    /** By tenant: what every sale does at that moment. */
    static final Map<String, Runnable> AT = new ConcurrentHashMap<>();

    @Override
    public String doctype() { return "PosSaleCost"; }

    @Override
    public void afterSave(Document cost) {
        Runnable stop = AT.get(TenantContext.require());
        if (stop != null) stop.run();
    }
}
