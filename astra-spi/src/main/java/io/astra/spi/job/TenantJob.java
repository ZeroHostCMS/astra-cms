package io.astra.spi.job;

/**
 * Background work an app runs for every tenant, every few seconds, on every pod. The kernel binds the tenant before
 * calling {@link #run()}. Several pods run the same job at the same time, so a job claims each piece of work before
 * doing it (for example with {@link io.astra.spi.doc.DocumentService#updateSystemFields}) and does calls to the
 * outside world after its claim committed, never inside a user's transaction.
 */
public interface TenantJob {

    /** Short name for logs, for example {@code carrier-booking}. */
    String name();

    void run();

    /**
     * Whether each tenant's run goes on beside everything else, for work that waits for somebody outside who may not answer.
     * Such a run holds up neither the other jobs nor any other tenant, and the next one of the same tenant starts only after
     * it has ended. Many tenants then run at once, so the job itself has to limit how much of the database it uses.
     */
    default boolean apart() { return false; }
}
