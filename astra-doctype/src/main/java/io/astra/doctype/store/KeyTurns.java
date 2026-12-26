package io.astra.doctype.store;

import io.astra.spi.tenant.TenantContext;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Lets the requests of this pod that carry one idempotency key run one after another. The database would make them wait
 * for each other too, but each with a connection in its hand: a few impatient clients repeating one slow request would
 * take the whole pool, and every tenant would wait with them. Here they wait before they take a connection.
 */
@ApplicationScoped
public class KeyTurns {

    /** Longer than a create normally takes, and short enough that a client still listens for the answer. */
    static final Duration WAIT = Duration.ofSeconds(10);

    private record Key(String tenant, String doctype, String key) { }

    private static final class Turn {
        final Semaphore free = new Semaphore(1, true);
        /** Requests that run or wait; changed only inside {@code turns.compute}, and the entry goes with the last one. */
        int users;
    }

    private final Map<Key, Turn> turns = new ConcurrentHashMap<>();

    /** Runs {@code work} once no other request of this pod works on the key; fails when that takes too long. */
    <T> T take(String doctype, String key, Supplier<T> work) {
        Key id = new Key(TenantContext.require(), doctype, key);
        Turn turn = turns.compute(id, (k, existing) -> {
            Turn t = existing == null ? new Turn() : existing;
            t.users++;
            return t;
        });
        try {
            if (!acquired(turn)) throw new KeyBusyException();
            try {
                return work.get();
            } finally {
                turn.free.release();
            }
        } finally {
            turns.computeIfPresent(id, (k, t) -> --t.users == 0 ? null : t);
        }
    }

    private static boolean acquired(Turn turn) {
        try {
            return turn.free.tryAcquire(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** How many keys requests of this pod run or wait for. */
    public int inUse() { return turns.size(); }
}
