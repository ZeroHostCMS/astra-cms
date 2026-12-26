package io.astra.apps.pos;

import java.time.LocalDateTime;
import java.util.List;

/**
 * What a customer buys, before any price is known.
 *
 * @param store the code of the store that sells
 * @param at    when it was rung up, on the wall clock of the shop: promotions run by weekday and hour
 */
public record Cart(String store, LocalDateTime at, List<Line> lines) {

    public Cart { lines = List.copyOf(lines); }

    /**
     * @param row     identifies the line within its receipt
     * @param item    the code of an item on sale
     * @param qty     whole pieces, above zero
     * @param options the chosen modifier options, sizes included, each written as {@code <group>:<option>} like in the price
     *                book, for example {@code SIZE:L}; the codes themselves consist of letters, digits, {@code -} and {@code _}
     */
    public record Line(String row, String item, int qty, List<String> options) {

        public Line { options = List.copyOf(options); }
    }
}
