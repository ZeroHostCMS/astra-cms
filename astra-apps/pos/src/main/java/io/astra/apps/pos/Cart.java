package io.astra.apps.pos;

import java.time.LocalDateTime;
import java.util.List;

/**
 * What a customer buys, before any price is known.
 *
 * @param store the code of the store that sells
 * @param at    when it was rung up, on the wall clock of the shop: promotions run by weekday and hour
 */
record Cart(String store, LocalDateTime at, List<Line> lines) {

    Cart { lines = List.copyOf(lines); }

    /**
     * @param row     identifies the line within its receipt
     * @param item    the code of an item on sale
     * @param qty     whole pieces, above zero
     * @param options the codes of the chosen modifier options, sizes included
     */
    record Line(String row, String item, int qty, List<String> options) {

        Line { options = List.copyOf(options); }
    }
}
