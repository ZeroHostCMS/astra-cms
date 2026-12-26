package io.astra.doctype.jobs;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.store.Tenants;
import io.astra.spi.i18n.RequestLocale;
import io.astra.spi.job.TenantJob;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.tenant.TenantProfile;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Runs every {@link TenantJob} once per tenant on each tick. A failing job is logged and does not stop the others; one that
 * runs {@link TenantJob#apart} cannot even hold them up.
 */
@ApplicationScoped
public class TenantJobRunner {

    private static final Logger LOG = Logger.getLogger(TenantJobRunner.class);

    @Inject Instance<TenantJob> jobs;
    @Inject AgroalDataSource dataSource;
    @Inject TenantProfile profile;

    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final ExecutorService apart = Executors.newVirtualThreadPerTaskExecutor();

    @Scheduled(every = "${astra.jobs.every:2s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
            skipExecutionIf = Scheduled.ApplicationNotRunning.class)
    void tick() {
        if (jobs.isUnsatisfied()) return;
        try {
            runAll();
        } catch (RuntimeException e) {
            LOG.warnf("tenant jobs skipped: %s", e.getMessage());
        }
    }

    /** One tick for every tenant. Jobs that run {@link TenantJob#apart} have been started when it returns, not ended. */
    public void runAll() {
        List<String> tenants = Tenants.list(dataSource);
        for (String tenant : tenants) startApart(tenant);   // first, so that none waits for the ordinary jobs of the others
        for (String tenant : tenants) {
            for (TenantJob job : jobs) if (!job.apart()) run(tenant, job);
        }
    }

    /** Starts the jobs of a tenant that run {@link TenantJob#apart}, unless their last run on this pod still goes on. */
    public void startApart(String tenant) {
        for (TenantJob job : jobs) {
            if (!job.apart()) continue;
            String key = job.name() + " " + tenant;
            if (!running.add(key)) continue;
            try {
                apart.execute(() -> {
                    try {
                        run(tenant, job);
                    } finally {
                        running.remove(key);
                    }
                });
            } catch (RejectedExecutionException e) {   // the pod is stopping
                running.remove(key);
            }
        }
    }

    /** Every job of one tenant, one after the other, to the end; for tests. */
    public void runFor(String tenant) {
        for (TenantJob job : jobs) run(tenant, job);
    }

    private void run(String tenant, TenantJob job) {
        try {
            // Nobody asked for a language here: what a job writes or sends is in the tenant's own.
            TenantContext.run(tenant, () -> RequestLocale.run(profile.defaultLocale(), null, job::run));
        } catch (RuntimeException e) {
            LOG.warnf("job %s failed in tenant %s: %s", job.name(), tenant, e.toString());
        }
    }

    /** What still waits for an answer is told to stop, and has a moment to write down how far it came. */
    @PreDestroy
    void stop() {
        apart.shutdownNow();
        try {
            if (!apart.awaitTermination(5, TimeUnit.SECONDS)) LOG.info("some jobs did not end in time; what they had claimed is taken over later");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
