package io.astra.apps.pos;

import java.math.BigDecimal;
import java.util.List;

/**
 * What a cart costs. Every amount is a whole number of the smallest unit of the tenant's base currency (a dong, a cent)
 * and includes VAT.
 *
 * @param total what the customer pays: the sum of {@link Line#net}
 * @param tax   the VAT inside {@code total}: the sum of {@link Line#tax}
 */
public record Priced(long total, long discount, long tax, List<Line> lines) {

    public Priced { lines = List.copyOf(lines); }

    /**
     * One line of the cart, in the order of the cart.
     *
     * @param unitPrice one piece with its options, before any promotion
     * @param discount  what the promotion takes off the whole line, zero without one
     * @param net       {@code unitPrice} times the quantity, less {@code discount}
     * @param promotion the name of the promotion that applied, or null
     * @param taxRate   the VAT rate in percent, or null for a line that is exempt or a company that pays tax on revenue
     * @param tax       the VAT inside {@code net}, rounded half up for each line
     */
    public record Line(String row, long unitPrice, long discount, long net, String promotion, BigDecimal taxRate, long tax) { }
}
