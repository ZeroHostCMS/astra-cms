package io.astra.doctype.ledger;

import io.agroal.api.AgroalDataSource;
import io.astra.doctype.stock.StockLedgerStore;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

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

    @Scheduled(every = "${astra.ledger.check-every:1m}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
            skipExecutionIf = Scheduled.ApplicationNotRunning.class)
    void check() {
        try {
            protectMonths(dataSource);
        } catch (SQLException e) {
            LOG.warnf("Ledger partitions not checked: %s", e.getMessage());
        }
    }

    /**
     * Adds the trigger against TRUNCATE to months of the general ledger that lack it. A pod of an older version can leave
     * one: its call to create a month may finish after the migration that brought the trigger, and after the first new pod
     * has started, so this runs again and again. It reads the catalogue only, unless a month needs the trigger. That one
     * is locked in a transaction of its own, which waits a second at most for open postings, and is tried again next time.
     */
    public static void protectMonths(DataSource dataSource) throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            conn.setAutoCommit(true);
            List<String> months = new ArrayList<>();
            try (ResultSet rs = st.executeQuery("SELECT inhrelid::regclass::text FROM pg_inherits WHERE inhparent = 'astra_ledger'::regclass "
                    + "AND NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid = inhrelid AND tgname = 'astra_ledger_no_truncate')")) {
                while (rs.next()) months.add(rs.getString(1));
            }
            if (months.isEmpty()) return;
            conn.setAutoCommit(false);
            for (String month : months) {
                try {
                    st.execute("SET LOCAL lock_timeout = '1s'");
                    st.execute("CREATE OR REPLACE TRIGGER astra_ledger_no_truncate BEFORE TRUNCATE ON " + month   // another pod may be first
                            + " FOR EACH STATEMENT EXECUTE FUNCTION astra_ledger_append_only()");
                    conn.commit();
                    LOG.infof("Ledger partition %s now refuses TRUNCATE", month);
                } catch (SQLException e) {
                    conn.rollback();
                    LOG.warnf("Ledger partition %s does not refuse TRUNCATE yet: %s", month, e.getMessage());
                }
            }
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
