package io.astra.apps.stock;

import io.astra.spi.doc.Document;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

/** Turns quantities in the units an Item lists into its stock unit, the only one the stock ledger knows. */
final class Units {

    /** Decimals the stock ledger keeps of a quantity. */
    static final int DECIMALS = 6;

    private Units() { }

    /** How many stock units one {@code unit} of the item holds; empty when the item does not list the unit. */
    static Optional<BigDecimal> factor(Document item, String unit) {
        if (unit == null) return Optional.empty();
        if (unit.equals(item.getString("stock_unit"))) return Optional.of(BigDecimal.ONE);
        return item.rows("units").stream().filter(r -> unit.equals(r.getString("unit"))).findFirst().map(r -> new BigDecimal(r.getString("factor")));
    }

    /** {@code qty} times {@code factor}, as the stock ledger keeps it. A quantity too small for that becomes zero. */
    static BigDecimal inStockUnits(BigDecimal qty, BigDecimal factor) {
        return qty.multiply(factor).setScale(DECIMALS, RoundingMode.HALF_UP);
    }
}
