package io.astra.doctype.stock;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Quantity, value and last known rate of one item in one warehouse, with the arithmetic that
 * {@link io.astra.spi.stock.StockLedger} describes. Nothing here divides a rounded rate back into a value: values are
 * split in proportion to quantities, so what rounding leaves over stays in the balance and is never lost.
 */
final class StockValue {

    static final int QTY_SCALE = 6;
    static final int RATE_SCALE = 6;
    static final int VALUE_SCALE = 4;

    private BigDecimal qty;
    private BigDecimal value;
    private BigDecimal lastRate;

    /** @param lastRate null when no receipt has told a rate yet */
    StockValue(BigDecimal qty, BigDecimal value, BigDecimal lastRate) {
        this.qty = qty;
        this.value = value;
        this.lastRate = lastRate;
    }

    BigDecimal qty() { return qty; }

    BigDecimal value() { return value; }

    BigDecimal lastRate() { return lastRate; }

    void lastRate(BigDecimal rate) { this.lastRate = rate; }

    void add(BigDecimal quantity, BigDecimal amount) {
        qty = qty.add(quantity);
        value = value.add(amount);
    }

    /** What issuing {@code out} costs: the stock's own value as far as it reaches, the last known rate beyond. */
    BigDecimal costOf(BigDecimal out) {
        if (qty.signum() <= 0) return atLastRate(out);
        if (out.compareTo(qty) >= 0) return value.add(atLastRate(out.subtract(qty)));
        return share(value, out, qty);
    }

    /**
     * How much a receipt of {@code in} for {@code cost}, still to be added, changes the value beyond its own cost. Only a
     * receipt into a shortage does: what it settles leaves with what was estimated for it, and costs what was paid now.
     */
    BigDecimal revaluationOnReceipt(BigDecimal in, BigDecimal cost) {
        if (qty.signum() >= 0) return BigDecimal.ZERO;
        BigDecimal after = qty.add(in);
        BigDecimal target = after.signum() < 0 ? share(value, after, qty) : share(cost, after, in);
        return target.subtract(value.add(cost));
    }

    /** What must be added for the value to fit the quantity again after rows were taken back; zero when it does. */
    BigDecimal misfit() {
        if (qty.signum() == 0) return value.negate();
        return qty.signum() * value.signum() < 0 ? atLastRate(qty).subtract(value) : BigDecimal.ZERO;
    }

    static BigDecimal valueOf(BigDecimal quantity, BigDecimal rate) {
        return quantity.multiply(rate).setScale(VALUE_SCALE, RoundingMode.HALF_UP);
    }

    static BigDecimal rateOf(BigDecimal amount, BigDecimal quantity) {
        return amount.divide(quantity, RATE_SCALE, RoundingMode.HALF_UP);
    }

    private BigDecimal atLastRate(BigDecimal quantity) {
        return lastRate == null ? BigDecimal.ZERO.setScale(VALUE_SCALE) : valueOf(quantity, lastRate);
    }

    private static BigDecimal share(BigDecimal amount, BigDecimal part, BigDecimal whole) {
        return amount.multiply(part).divide(whole, VALUE_SCALE, RoundingMode.HALF_UP);
    }
}
