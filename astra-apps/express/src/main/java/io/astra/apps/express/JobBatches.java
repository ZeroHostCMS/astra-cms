package io.astra.apps.express;

import io.astra.spi.doc.Document;
import io.astra.spi.i18n.RequestLocale;
import io.astra.spi.release.Releases;
import io.astra.spi.tenant.TenantContext;

import java.time.Duration;
import java.time.Instant;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

/**
 * Runs a background job's work items a few at a time instead of one after another. A job item that calls a partner
 * (a carrier booking, a tax invoice) waits tens of milliseconds on the network; done serially, one pod booked about ten
 * waybills a second and the queue grew without bound under steady order traffic (docs/benchmark.md). Items are
 * shuffled first, so pods that read the same batch claim different documents instead of racing for the same ones.
 */
final class JobBatches {

    private static final System.Logger LOG = System.getLogger(JobBatches.class.getName());

    private JobBatches() { }

    /** A document left by its pod this long is taken by any pod: the owner may be slow, restarting or gone. */
    static final Duration STEAL_AFTER = Duration.ofSeconds(10);

    /**
     * This pod's share of {@code items}: the ones whose name hashes to this pod among the live pods, plus any item
     * older than {@link #STEAL_AFTER}. Without it, whichever pod's tick came first claimed the whole queue, so a canary
     * pod saw almost no calls and its release never collected the healthy calls it needs to be promoted.
     */
    static List<Document> share(List<Document> items, Releases releases) {
        List<String> pods = releases.livePods();
        if (pods.size() <= 1) return items;
        int me = Math.max(0, pods.indexOf(releases.pod()));
        Instant stale = Instant.now().minus(STEAL_AFTER);
        List<Document> mine = new ArrayList<>();
        for (Document d : items) {
            if (Math.floorMod(d.name().hashCode(), pods.size()) == me || d.modifiedAt().isBefore(stale)) mine.add(d);
        }
        return mine;
    }

    /** Calls {@code work} for every item, at most {@code parallel} at once, in the current tenant; returns when all are done. */
    static void forEach(List<Document> items, int parallel, Consumer<Document> work) {
        if (items.isEmpty()) return;
        List<Document> order = new ArrayList<>(items);
        Collections.shuffle(order);
        String tenant = TenantContext.require();
        Locale locale = RequestLocale.locale();   // scoped values do not follow work onto another executor's threads
        Semaphore slots = new Semaphore(parallel);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Document item : order) {
                slots.acquireUninterruptibly();
                threads.submit(() -> {
                    try {
                        TenantContext.run(tenant, () -> RequestLocale.run(locale, null, () -> work.accept(item)));
                    } catch (RuntimeException e) {
                        // one item failing (a document changed meanwhile, a database hiccup) must not stop the batch
                        LOG.log(System.Logger.Level.WARNING, "job item {0} failed: {1}", item.name(), e.toString());
                    } finally {
                        slots.release();
                    }
                });
            }
        }
    }
}
