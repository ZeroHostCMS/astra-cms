package io.astra.spi.money;

import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;

/**
 * An amount and the ISO 4217 currency it is in. The amount never has more decimals than the currency: rounding is a
 * business decision, so it is asked for with {@link #rounded} and never happens on the way in.
 */
public record Money(BigDecimal amount, Currency currency) {

    public Money {
        if (amount == null || currency == null) throw new IllegalArgumentException("an amount needs a currency");
        if (!fits(amount, currency)) {
            throw new InvalidArgumentException(Message.of("money.amount.too-precise", "amount", amount.toPlainString(),
                    "currency", currency.getCurrencyCode(), "digits", currency.getDefaultFractionDigits()));
        }
        amount = amount.setScale(currency.getDefaultFractionDigits());
    }

    /** From the smallest unit: 1234 in USD is 12.34, in VND 1234, in KWD 1.234. */
    public static Money ofMinor(long minorUnits, Currency currency) {
        return new Money(BigDecimal.valueOf(minorUnits, currency.getDefaultFractionDigits()), currency);
    }

    /** {@code amount} rounded half up to what the currency can express. */
    public static Money rounded(BigDecimal amount, Currency currency) {
        return new Money(amount.setScale(currency.getDefaultFractionDigits(), RoundingMode.HALF_UP), currency);
    }

    public static Money zero(Currency currency) { return ofMinor(0, currency); }

    /** The amount in the currency's smallest unit. */
    public long minorUnits() { return amount.unscaledValue().longValueExact(); }

    public Money plus(Money other) { return new Money(amount.add(same(other).amount), currency); }

    public Money minus(Money other) { return new Money(amount.subtract(same(other).amount), currency); }

    public int signum() { return amount.signum(); }

    /** Whether the currency can express {@code amount} exactly (VND has no decimals, KWD has three). */
    public static boolean fits(BigDecimal amount, Currency currency) {
        return amount.stripTrailingZeros().scale() <= currency.getDefaultFractionDigits();
    }

    /** The currency of an ISO 4217 code; codes that are not money ({@code XXX}, gold, test codes) are refused too. */
    public static Currency currency(String code) {
        try {
            Currency c = Currency.getInstance(code);
            if (c.getDefaultFractionDigits() >= 0) return c;
        } catch (IllegalArgumentException e) {
            // reported below like the codes that are not money
        }
        throw new InvalidArgumentException(Message.of("money.currency.invalid", "value", code));
    }

    private Money same(Money other) {
        if (!currency.equals(other.currency)) {
            throw new InvalidArgumentException(Message.of("money.currency.mismatch",
                    "left", currency.getCurrencyCode(), "right", other.currency.getCurrencyCode()));
        }
        return other;
    }

    /** {@code 12.34 USD}: for logs; people are shown the form of their own language. */
    @Override
    public String toString() { return amount.toPlainString() + " " + currency.getCurrencyCode(); }
}
