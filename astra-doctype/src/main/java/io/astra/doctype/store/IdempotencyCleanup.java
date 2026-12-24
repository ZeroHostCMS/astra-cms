package io.astra.doctype.store;

import io.astra.spi.job.TenantJob;
import io.astra.spi.tenant.TenantContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deletes expired idempotency keys, one bounded batch per run, so that no transaction holds many rows. A tenant with
 * more to delete is visited again on the next tick, any other after an hour.
 */
@ApplicationScoped
public class IdempotencyCleanup implements TenantJob {

    private static final int BATCH = 1000;
    private static final long PAUSE = Duration.ofHours(1).toNanos();

    @Inject IdempotencyStore keys;

    /** When this pod last found a tenant clean, by {@link System#nanoTime()}. */
    private final Map<String, Long> clean = new ConcurrentHashMap<>();

    @Override public String name() { return "idempotency-cleanup"; }

    @Override
    public void run() {
        String tenant = TenantContext.require();
        Long last = clean.get(tenant);
        if (last != null && System.nanoTime() - last < PAUSE) return;
        if (keys.deleteExpired(BATCH) < BATCH) clean.put(tenant, System.nanoTime());
    }
}
