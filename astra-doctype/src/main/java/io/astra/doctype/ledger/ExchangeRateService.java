package io.astra.doctype.ledger;

import io.astra.doctype.store.ProjectionIndexer;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.money.ExchangeRates;
import io.astra.spi.money.Money;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Optional;

/** {@link ExchangeRates} from the tenant's {@code ExchangeRate} documents, read in the caller's transaction. */
@ApplicationScoped
public class ExchangeRateService implements ExchangeRates {

    static final String DOCTYPE = "ExchangeRate";
    /** Decimals a rate is kept with; enough for one đồng in a strong currency to stay exact over any real amount. */
    static final int SCALE = 14;

    private record Found(BigDecimal rate, boolean inverted, LocalDate since) { }

    @Inject TenantTransactions tx;

    @Override
    public BigDecimal rate(Currency from, Currency to, LocalDate date) {
        if (from.equals(to)) return BigDecimal.ONE;
        Found f = require(from, to, date);
        return f.inverted() ? BigDecimal.ONE.divide(f.rate(), SCALE, RoundingMode.HALF_UP) : f.rate();
    }

    @Override
    public Money convert(Money money, Currency to, LocalDate date) {
        if (money.currency().equals(to)) return money;
        if (money.signum() == 0) return Money.zero(to);
        Found f = require(money.currency(), to, date);
        // Dividing by the declared rate, instead of multiplying by its rounded inverse, keeps large amounts exact.
        BigDecimal converted = f.inverted() ? money.amount().divide(f.rate(), SCALE, RoundingMode.HALF_UP) : money.amount().multiply(f.rate());
        return Money.rounded(converted, to);
    }

    /** The rate in force: the later of the two directions when both are declared, the direct one on the same day. */
    private Found require(Currency from, Currency to, LocalDate date) {
        Optional<Found> direct = latest(from, to, date, false);
        Optional<Found> inverse = latest(to, from, date, true);
        if (direct.isPresent() && inverse.isPresent()) return inverse.get().since().isAfter(direct.get().since()) ? inverse.get() : direct.get();
        return direct.or(() -> inverse).orElseThrow(() -> DocValidationException.of("money.rate.missing",
                "from", from.getCurrencyCode(), "to", to.getCurrencyCode(), "date", date));
    }

    private Optional<Found> latest(Currency from, Currency to, LocalDate date, boolean inverted) {
        return tx.inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT " + field("rate") + ", " + field("effective_date") + " FROM astra_doc WHERE doctype = ? "
                            + "AND " + field("from_currency") + " = ? AND " + field("to_currency") + " = ? "
                            + "AND " + field("effective_date") + " <= ? ORDER BY " + field("effective_date") + " DESC LIMIT 1")) {
                ps.setString(1, DOCTYPE);
                ps.setString(2, from.getCurrencyCode());
                ps.setString(3, to.getCurrencyCode());
                ps.setString(4, date.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new Found(new BigDecimal(rs.getString(1)), inverted, LocalDate.parse(rs.getString(2))))
                            : Optional.empty();
                }
            }
        });
    }

    /** The indexed accessor of the projections, so that {@code from_currency} is found through its index. */
    private static String field(String name) {
        return ProjectionIndexer.ACCESSOR + "(data, '" + name + "')";
    }
}
