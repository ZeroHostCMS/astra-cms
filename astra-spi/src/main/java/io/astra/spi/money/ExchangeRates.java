package io.astra.spi.money;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;

/**
 * The current tenant's exchange rates, from its {@code ExchangeRate} documents. The rate of a day is the latest one
 * effective on or before it; a pair declared only the other way round is inverted. A pair without a rate is refused
 * with {@code money.rate.missing}: a rate is never guessed, nor derived through a third currency.
 */
public interface ExchangeRates {

    /** How many units of {@code to} one unit of {@code from} is worth on {@code date}; 1 for the same currency. */
    BigDecimal rate(Currency from, Currency to, LocalDate date);

    /** {@code money} in {@code to} at the rate of {@code date}, rounded half up to what that currency can express. */
    Money convert(Money money, Currency to, LocalDate date);
}
