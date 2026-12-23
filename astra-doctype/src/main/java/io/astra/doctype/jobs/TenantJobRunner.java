package io.astra.doctype.jobs;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.store.Tenants;
import io.astra.spi.i18n.RequestLocale;
import io.astra.spi.job.TenantJob;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.tenant.TenantProfile;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/** Runs every {@link TenantJob} once per tenant on each tick. A failing job is logged and does not stop the others. */
@ApplicationScoped
public class TenantJobRunner {

    private static final Logger LOG = Logger.getLogger(TenantJobRunner.class);

    @Inject Instance<TenantJob> jobs;
    @Inject AgroalDataSource dataSource;
    @Inject TenantProfile profile;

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

    /** One tick for every tenant; also called directly by tests. */
    public void runAll() {
        for (String tenant : Tenants.list(dataSource)) runFor(tenant);
    }

    public void runFor(String tenant) {
        for (TenantJob job : jobs) {
            try {
                // Nobody asked for a language here: what a job writes or sends is in the tenant's own.
                TenantContext.run(tenant, () -> RequestLocale.run(profile.defaultLocale(), null, job::run));
            } catch (RuntimeException e) {
                LOG.warnf("job %s failed in tenant %s: %s", job.name(), tenant, e.toString());
            }
        }
    }
}
