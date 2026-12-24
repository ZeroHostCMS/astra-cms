package io.astra.doctype.ledger;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.stock.StockLedgerStore;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;

/** Creates this month's and the next two months' partitions of the general and the stock ledger at startup, before postings need them.
 * A tenant whose zone is ahead of or behind UTC posts at most a day off this calendar, inside the months created here. */
@ApplicationScoped
public class LedgerPartitions {

    private static final Logger LOG = Logger.getLogger(LedgerPartitions.class);

    @Inject AgroalDataSource dataSource;
    @Inject LedgerStore ledger;
    @Inject StockLedgerStore stock;

    void onStart(@Observes StartupEvent ev) {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            for (int i = 0; i < 3; i++) {
                LocalDate month = LocalDate.now(ZoneOffset.UTC).plusMonths(i);
                ensure("Ledger", month, () -> ledger.ensurePartition(conn, month));
                ensure("Stock ledger", month, () -> stock.ensurePartition(conn, month));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot prepare ledger partitions", e);
        }
    }

    private static void ensure(String what, LocalDate month, Creation creation) {
        try {
            creation.run();
        } catch (SQLException e) {
            // Another pod may be creating the same partition; the next posting retries.
            LOG.warnf("%s partition for %s not created yet: %s", what, month.withDayOfMonth(1), e.getMessage());
        }
    }

    @FunctionalInterface
    private interface Creation { void run() throws SQLException; }
}
