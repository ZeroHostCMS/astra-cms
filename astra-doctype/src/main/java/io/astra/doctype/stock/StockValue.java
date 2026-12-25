package io.astra.doctype.stock;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Quantity, value and last known rate of one item in one warehouse, with the arithmetic that
 * {@link io.astra.spi.stock.StockLedger} describes. Nothing here divides a rounded rate back into a value: values are
 * split in proportion to quantities, so what rounding leaves over stays in the balance and is never lost. Every value is
 * rounded to what the currency can pay, because the general ledger could not carry anything finer.
 */
final class StockValue {

    static final int QTY_SCALE = 6;
    static final int RATE_SCALE = 6;
    static final int VALUE_SCALE = 4;

    /** An average this many times above or below the last known rate is an accident of a reversal, not a price. */
    private static final BigDecimal FAR = BigDecimal.valueOf(2);

    private final int digits;
    private BigDecimal qty;
    private BigDecimal value;
    private BigDecimal lastRate;

    /**
     * @param digits   decimals of the currency values are in
     * @param lastRate null when no receipt has told a rate yet
     */
    StockValue(int digits, BigDecimal qty, BigDecimal value, BigDecimal lastRate) {
        this.digits = digits;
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

    /**
     * What {@code counted} units are worth, when more are counted than there should be. Goods found are like the goods they
     * are found with, unless those are worth nothing and so tell no average. What a shortage is worth is an estimate of
     * goods that are gone, so after one only the goods counted have a value.
     */
    BigDecimal worthOf(BigDecimal counted) {
        if (qty.signum() <= 0) return atLastRate(counted);
        BigDecimal found = counted.subtract(qty);
        return value.add(value.signum() > 0 ? share(value, found, qty) : atLastRate(found));
    }

    /**
     * What must be added for the value to fit the quantity again after rows were taken back; zero when it does. Goods left
     * at an average far from the last known rate are corrected as well, unless they had such an average before and the
     * reversal is not what caused it: cancelling one sale must not revalue stock bought long ago at another price.
     *
     * @param qtyBefore   the balance before the reversal
     * @param valueBefore the balance before the reversal
     */
    BigDecimal misfit(BigDecimal qtyBefore, BigDecimal valueBefore) {
        if (qty.signum() == 0) return value.negate();
        BigDecimal correction = atLastRate(qty).subtract(value);
        if (qty.signum() * value.signum() < 0) return correction;
        if (qty.signum() < 0 || lastRate == null || lastRate.signum() == 0) return BigDecimal.ZERO;
        if (!far(value, qty, lastRate, BigDecimal.ONE)) return BigDecimal.ZERO;
        boolean alreadySo = qtyBefore.signum() > 0 && far(valueBefore, qtyBefore, lastRate, BigDecimal.ONE) && !far(value, qty, valueBefore, qtyBefore);
        return alreadySo ? BigDecimal.ZERO : correction;
    }

    /** Whether one average, amount ÷ quantity, is more than {@link #FAR} times the other or less than that part of it. */
    private static boolean far(BigDecimal amount, BigDecimal quantity, BigDecimal otherAmount, BigDecimal otherQuantity) {
        BigDecimal one = amount.multiply(otherQuantity);
        BigDecimal other = otherAmount.multiply(quantity);
        return one.compareTo(other.multiply(FAR)) > 0 || other.compareTo(one.multiply(FAR)) > 0;
    }

    /** Rounded to what the currency can pay, and kept with the decimals of the column. */
    BigDecimal payable(BigDecimal amount) {
        return amount.setScale(digits, RoundingMode.HALF_UP).setScale(VALUE_SCALE);
    }

    BigDecimal valueOf(BigDecimal quantity, BigDecimal rate) { return payable(quantity.multiply(rate)); }

    static BigDecimal rateOf(BigDecimal amount, BigDecimal quantity) {
        return amount.divide(quantity, RATE_SCALE, RoundingMode.HALF_UP);
    }

    private BigDecimal atLastRate(BigDecimal quantity) {
        return lastRate == null ? BigDecimal.ZERO.setScale(VALUE_SCALE) : valueOf(quantity, lastRate);
    }

    private BigDecimal share(BigDecimal amount, BigDecimal part, BigDecimal whole) {
        return amount.multiply(part).divide(whole, digits, RoundingMode.HALF_UP).setScale(VALUE_SCALE);
    }
}
