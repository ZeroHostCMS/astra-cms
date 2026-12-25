package io.astra.apps.pos;

import io.astra.spi.stock.Consumption;

/**
 * Everything a till needs to price a cart without a connection: the menu, the modifiers, the promotions with the times
 * they run, and how the company pays VAT. A book never changes, so a sale is priced again with the one the till used.
 */
public interface PriceBook {

    /** Identifies this exact content within the tenant. */
    String version();

    /**
     * @throws PriceBookException when the cart names something the book does not contain or a choice it does not allow, or
     *                            holds more than a till may sell at once; with {@code pos.price-book.rules-unknown} when the
     *                            book was made for price rules that this server does not have, whatever the cart holds
     */
    Priced price(Cart cart);

    /**
     * What a line means for the stock: its size, and what its options add, take away or set to a share of the recipe. Like
     * recipes, these effects are read as they are now and not as they were when the book was made: tills may read a book,
     * and what a drink is made of is not for them. Call it from a lifecycle hook, as {@link Consumption}.
     *
     * @throws PriceBookException as {@link #price}
     */
    Consumption.Line consumption(Cart.Line line);
}
