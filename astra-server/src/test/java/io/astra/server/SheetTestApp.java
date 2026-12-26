package io.astra.server;

import io.astra.spi.app.AstraApp;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.money.Money;
import jakarta.enterprise.context.ApplicationScoped;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Test-only app: a document with rows whose hook computes read-only cells, copies a row and adds one when told to and, on submit, adds another. */
@ApplicationScoped
public class SheetTestApp implements AstraApp {

    @Override public String id() { return "io.astra.test.sheet"; }

    @Override public String version() { return "0.0.0"; }

    @Override public List<String> doctypeResources() {
        // The parent first: a Table may name a DocType that is registered after it.
        return List.of("META-INF/astra/doctypes/test-sheet.doctype.yaml", "META-INF/astra/doctypes/test-sheet-line.doctype.yaml");
    }

    @ApplicationScoped
    public static class SheetHook implements DocLifecycleHook {

        @Override public String doctype() { return "TestSheet"; }

        @Override public void beforeSave(Document sheet) {
            miscount(sheet, "beforeSave");
            BigDecimal total = BigDecimal.ZERO;
            if ("split".equals(sheet.get("note"))) {
                List<Object> lines = new ArrayList<>((List<?>) sheet.get("lines"));
                lines.add(new LinkedHashMap<>(sheet.rows("lines").getFirst().data()));
                lines.add(new LinkedHashMap<>(Map.of("qty", 1, "price", 0)));
                sheet.set("lines", lines).set("note", null);
            }
            for (Document.Row line : sheet.rows("lines")) {
                if (line.get("ticket") == null) line.set("ticket", UUID.randomUUID().toString());
                BigDecimal amount = Money.rounded(line.money("price").amount().multiply(new BigDecimal(line.getString("qty"))),
                        line.currencyOf("price")).amount();
                line.set("amount", amount).set("checked_at", "2026-12-24T03:00:00Z");
                total = total.add(amount);
            }
            sheet.set("total", total);
        }

        @Override public void onSubmit(Document sheet) {
            miscount(sheet, "onSubmit");
            if (!Boolean.TRUE.equals(sheet.get("gift"))) return;
            List<Object> lines = new ArrayList<>((List<?>) sheet.get("lines"));
            lines.add(Map.of("qty", 1));
            sheet.set("lines", lines);
        }

        @Override public void onCancel(Document sheet) { miscount(sheet, "onCancel"); }

        /** A hook with a mistake in it: the method the sheet's note names writes text into a whole number. */
        private static void miscount(Document sheet, String method) {
            if (method.equals(sheet.get("note"))) sheet.set("line_count", "many");
        }
    }
}
