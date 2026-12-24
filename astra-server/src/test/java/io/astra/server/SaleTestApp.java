package io.astra.server;

import io.astra.spi.app.AstraApp;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.hook.DocLifecycleHook;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Test-only app: a sale whose hooks count their runs, write a second document and do what a test tells them to. */
@ApplicationScoped
public class SaleTestApp implements AstraApp {

    @Override public String id() { return "io.astra.test.sale"; }

    @Override public String version() { return "0.0.0"; }

    @Override public List<String> doctypeResources() {
        return List.of("META-INF/astra/doctypes/test-sale.doctype.yaml", "META-INF/astra/doctypes/test-payout.doctype.yaml");
    }

    @ApplicationScoped
    public static class SaleHook implements DocLifecycleHook {

        /** Runs of each hook, by hook and receipt; a run counts even when its transaction rolls back. */
        static final Map<String, Integer> RUNS = new ConcurrentHashMap<>();
        /** What onSubmit does for a receipt, besides its own work. */
        static final Map<String, Runnable> ON_SUBMIT = new ConcurrentHashMap<>();

        @Inject DocumentService docs;

        static int runs(String hook, String receipt) { return RUNS.getOrDefault(hook + " " + receipt, 0); }

        private static void count(String hook, Document sale) { RUNS.merge(hook + " " + sale.getString("receipt"), 1, Integer::sum); }

        @Override public String doctype() { return "TestSale"; }

        @Override public void beforeSave(Document sale) { count("beforeSave", sale); }

        @Override public void afterSave(Document sale) { count("afterSave", sale); }

        @Override
        public void onSubmit(Document sale) {
            count("onSubmit", sale);
            docs.insert("TestParcelCode", Map.of("code", sale.getString("receipt")), sale.owner());
            sale.set("stamp", "submitted");
            ON_SUBMIT.getOrDefault(sale.getString("receipt"), () -> { }).run();
        }
    }
}
