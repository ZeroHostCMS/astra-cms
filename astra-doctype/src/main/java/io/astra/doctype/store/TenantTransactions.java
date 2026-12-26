package io.astra.doctype.store;

import io.agroal.api.AgroalDataSource;
import io.astra.spi.tenant.TenantContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One database transaction per kernel operation, with the current tenant bound for row-level security.
 * The open connection is carried in a {@link ScopedValue}, so every store that runs inside the scope
 * (documents, ledger) joins the same transaction and commits or rolls back with it.
 */
@ApplicationScoped
public class TenantTransactions {

    private static final ScopedValue<Connection> TX = ScopedValue.newInstance();
    /** The turn that the open transaction has taken; see {@link #claimTurn}. */
    private static final ScopedValue<AtomicReference<Turn>> TURN = ScopedValue.newInstance();

    @Inject AgroalDataSource dataSource;

    /**
     * Opens a transaction, binds the tenant for row-level security, runs the work, commits.
     * When a transaction is already open in this scope, the work joins it instead.
     */
    public <T> T inTenantTx(SqlWork<T> work) {
        if (TX.isBound()) {
            try {
                return work.run(TX.get());
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        String tenant = TenantContext.require();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement("SELECT set_config('astra.tenant', ?, true)")) {
                    ps.setString(1, tenant);
                    ps.execute();
                }
                T result = ScopedValue.where(TX, conn).where(TURN, new AtomicReference<>()).call(() -> work.run(conn));
                conn.commit();
                recordCommitLsn(conn);
                return result;
            } catch (Throwable e) {   // an Error too: closing a connection with open work would commit what was done so far
                try {
                    conn.rollback();
                } catch (SQLException lost) {
                    e.addSuppressed(lost);   // the database takes back the work of a lost connection by itself
                }
                if (e instanceof RuntimeException re) throw re;
                if (e instanceof Error error) throw error;
                throw new IllegalStateException(e);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("database error", e);
        }
    }

    /**
     * For a write request that reports {@code X-Tx-LSN}: the WAL position read on this connection right after the
     * commit, so it covers the commit without taking a second connection from the pool.
     */
    private static void recordCommitLsn(Connection conn) {
        io.astra.doctype.sync.CommitLsn holder = io.astra.doctype.sync.CommitLsn.ifWanted();
        if (holder == null) return;
        try {
            conn.setAutoCommit(true);
            try (PreparedStatement ps = conn.prepareStatement("SELECT pg_current_wal_lsn()::text");
                 java.sql.ResultSet rs = ps.executeQuery()) {
                if (rs.next()) holder.record(rs.getString(1));
            }
        } catch (SQLException e) {
            // The work is committed; without a recorded position the response filter reads it the old way.
        }
    }

    /** Whether the caller is already inside a transaction, so what it reads may still be rolled back. */
    public static boolean open() {
        return TX.isBound();
    }

    record Turn(String doctype, String name, boolean alone) { }

    /**
     * Notes that the open transaction takes its turn at a document.
     *
     * @return false when it has that turn already
     * @throws IllegalStateException for a second turn or a stronger one, and outside a transaction
     */
    static boolean claimTurn(Turn turn) {
        if (!open()) throw new IllegalStateException("a turn needs an open transaction: it would end at once");
        Turn has = TURN.get().get();
        if (has == null) {
            TURN.get().set(turn);
            return true;
        }
        if (has.doctype().equals(turn.doctype()) && has.name().equals(turn.name()) && (has.alone() || !turn.alone())) return false;
        throw new IllegalStateException("this transaction has " + has + " and asks for " + turn + "; with two, transactions could wait for each other");
    }

    @FunctionalInterface
    public interface SqlWork<T> { T run(Connection conn) throws Exception; }
}
