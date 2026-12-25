package io.astra.server;

import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService.Selection;
import io.astra.spi.tenant.TenantContext;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Several lists read at one moment, with only the fields that were asked for. */
@QuarkusTest
class FindTogetherTest {

    @Inject DocumentStore store;
    @Inject TenantTransactions tx;

    private void group(String code, String title, boolean active) {
        store.insert("ItemGroup", Map.of("code", code, "title", title, "active", active), "fixture");
    }

    private static List<String> names(List<Document> documents) { return documents.stream().map(Document::name).toList(); }

    @Test
    void eachListHasItsOwnFiltersFieldsAndLimit() {
        TenantContext.run("tog-lists", () -> {
            for (String code : List.of("A", "B", "C")) group(code, "Group " + code, !code.equals("B"));
            store.insert("UoM", Map.of("code", "CUP", "title", "Cup"), "fixture");
            store.insert("Item", Map.of("code", "TEA", "title", "Tea", "group", "A", "stock_unit", "CUP", "sale_price", 30000,
                    "image", Base64.getEncoder().encodeToString(new byte[5000]), "units", List.of()), "u-1");
            List<List<Document>> found = store.findTogether(List.of(
                    new Selection("Item", Map.of(), List.of("title", "sale_price"), 10),
                    new Selection("ItemGroup", Map.of("active", "true"), List.of("title"), 10),
                    new Selection("ItemGroup", Map.of(), List.of(), 2),
                    new Selection("Store", Map.of(), List.of("title"), 10)));
            assertEquals(4, found.size());
            Document tea = found.get(0).getFirst();
            assertEquals(Set.of("title", "sale_price"), tea.data().keySet());
            assertEquals(30000, tea.money("sale_price").minorUnits());
            assertNull(tea.get("image"));
            assertEquals(List.of("u-1", 1, 0), List.of(tea.owner(), tea.version(), tea.docstatus()));
            assertEquals(List.of("C", "A"), names(found.get(1)));   // newest first, as in find
            assertEquals(names(store.find("ItemGroup", Map.of(), 2)), names(found.get(2)));
            assertEquals(Map.of(), found.get(2).getFirst().data());
            assertEquals(List.of(), found.get(3));
            assertEquals(List.of(), store.findTogether(List.of()));
            assertThrows(IllegalArgumentException.class, () -> store.findTogether(List.of(new Selection("Item", Map.of(), List.of("cost"), 1))));
        });
    }

    @Test
    void otherTenantsAreNotFound() {
        TenantContext.run("tog-iso-a", () -> group("SECRET", "Secret", true));
        TenantContext.run("tog-iso-b", () -> assertEquals(List.of(List.of(), List.of()), store.findTogether(List.of(
                new Selection("ItemGroup", Map.of(), List.of("title"), 10), new Selection("ItemGroup", Map.of("code", "SECRET"), List.of("title"), 10)))));
    }

    @Test
    void aChangeOfTwoDocumentsIsSeenInBothListsOrInNone() throws Exception {
        TenantContext.run("tog-moment", () -> {
            group("G", "0", true);
            store.insert("UoM", Map.of("code", "U", "title", "0"), "fixture");
        });
        AtomicBoolean stop = new AtomicBoolean();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Integer> writer = threads.submit(() -> TenantContext.call("tog-moment", () -> {
                int n = 0;
                while (!stop.get()) {
                    String title = String.valueOf(++n);
                    tx.inTenantTx(conn -> {
                        store.update("ItemGroup", "G", Map.of("title", title));
                        return store.update("UoM", "U", Map.of("title", title));
                    });
                }
                return n;
            }));
            try {
                TenantContext.run("tog-moment", () -> {
                    for (int i = 0; i < 1000; i++) {
                        List<List<Document>> found = store.findTogether(List.of(new Selection("ItemGroup", Map.of(), List.of("title"), 1), new Selection("UoM", Map.of(), List.of("title"), 1)));
                        assertEquals(found.get(0).getFirst().get("title"), found.get(1).getFirst().get("title"));
                    }
                });
            } finally {
                stop.set(true);
            }
            assertTrue(writer.get() > 10, "the writer hardly ran");
        }
    }
}
