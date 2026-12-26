package io.astra.apps.pos;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * The only three places where an amount is divided. Products are worked out without a size limit (BigInteger here, BigInt
 * on a till), so nothing is lost on the way; amounts themselves are whole numbers up to {@link #MAX}.
 */
final class Amounts {

    /** The largest whole number that JavaScript keeps exactly. */
    static final long MAX = 9_007_199_254_740_991L;

    private Amounts() { }

    /** {@code percent} per cent of an amount, rounded half up. */
    static long percentOf(long amount, BigDecimal percent) {
        return halfUp(times(amount, part(percent)), whole(percent));
    }

    /** The VAT inside an amount that includes it, rounded half up: 8 of 108 at 8 %. */
    static long vatInside(long amount, BigDecimal rate) {
        return halfUp(times(amount, part(rate)), whole(rate).add(part(rate)));
    }

    /**
     * Splits {@code total} in proportion to {@code weights}, which add up to at least as much. Each share is what the
     * weights up to and including its own are entitled to, rounded down, less what was given out before. So the shares
     * add up to {@code total} exactly, none is below zero, and none is larger than its weight.
     */
    static long[] split(long total, long[] weights) {
        long[] shares = new long[weights.length];
        BigInteger sum = BigInteger.ZERO;
        for (long w : weights) sum = sum.add(BigInteger.valueOf(w));
        if (sum.signum() == 0) return shares;
        BigInteger reached = BigInteger.ZERO;
        long given = 0;
        for (int i = 0; i < weights.length; i++) {
            reached = reached.add(BigInteger.valueOf(weights[i]));
            long upToHere = times(total, reached).divide(sum).longValueExact();
            shares[i] = upToHere - given;
            given = upToHere;
        }
        return shares;
    }

    /** A percentage as a fraction of whole numbers: 12.5 % is 125 in 1000. */
    private static BigInteger part(BigDecimal percent) { return percent.unscaledValue(); }

    private static BigInteger whole(BigDecimal percent) { return BigInteger.TEN.pow(percent.scale() + 2); }

    private static BigInteger times(long amount, BigInteger by) { return BigInteger.valueOf(amount).multiply(by); }

    private static long halfUp(BigInteger dividend, BigInteger divisor) {
        return dividend.shiftLeft(1).add(divisor).divide(divisor.shiftLeft(1)).longValueExact();
    }
}
