package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.doc.DocumentService.LockMode;
import io.astra.spi.i18n.Message;
import io.astra.spi.tenant.TenantProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Works out what a return gives back. The pieces of a sold line are given back one after another, and each has its fixed
 * share of the money, of the VAT and of what the line took from stock. So however many returns there are, together they
 * give back at most what was sold, and exactly that once every piece is back.
 */
@ApplicationScoped
class Returns {

    /** More returns than one receipt can sensibly have. All of them must be counted, so one more is refused. */
    private static final int MAX_RETURNS = 1000;

    @Inject DocumentService docs;
    @Inject TenantProfile tenant;

    /**
     * Pieces of an original line that a return gives back.
     *
     * @param row     the return's own line
     * @param line    the original's line
     * @param before  pieces given back earlier
     * @param upTo    pieces given back once this return counts
     * @param sold    pieces that were sold
     * @param restock whether the goods go back into stock
     */
    record Pieces(String row, String line, int before, int upTo, int sold, boolean restock) { }

    record Filled(Document original, List<Pieces> pieces) { }

    /**
     * Fills in the lines and the total of a return from the receipt it gives back.
     *
     * @param lock whether to hold the original until this transaction ends. Of two returns of one receipt the second then
     *             waits, and counts what the first gave back. A draft only shows how things are now.
     */
    Filled fill(Document sale, boolean lock) {
        String name = sale.getString("original");
        Document original = docs.get(Pos.SALE, name).filter(o -> o.docstatus() == 1 && !PosSaleHook.isReturn(o))
                .orElseThrow(() -> DocValidationException.of("pos.return.not-a-sale", "field", "original", "original", name));
        if (lock) docs.lock(Pos.SALE, name, LockMode.EXCLUSIVE);   // a submitted sale, which nothing changes any more, so what was read stays true
        Map<String, Integer> returned = returned(name);
        Map<String, Document.Row> sold = new HashMap<>();
        for (Document.Row line : original.rows("lines")) sold.put(line.id(), line);
        int decimals = tenant.baseCurrency().getDefaultFractionDigits();

        List<Message> errors = new ArrayList<>();
        List<Pieces> pieces = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal discount = BigDecimal.ZERO;
        BigDecimal tax = BigDecimal.ZERO;
        int i = 0;
        for (Document.Row row : sale.rows("lines")) {
            String at = "lines[" + i++ + "].";
            String line = row.getString("original_line");
            Document.Row of = sold.get(line);
            if (of == null || !of.getString("item").equals(row.getString("item"))) {
                errors.add(Message.of("pos.return.line-unknown", "field", at + "original_line", "item", row.getString("item")));
                continue;
            }
            int quantity = SaleForm.quantity(row);
            int all = SaleForm.quantity(of);
            int before = returned.getOrDefault(line, 0);
            if (quantity > all - before) {   // not before + quantity, which can be too large for an int
                errors.add(Message.of("pos.return.too-many-pieces", "field", at + "quantity", "left", all - before, "item", row.getString("item")));
                continue;
            }
            returned.put(line, before + quantity);   // another row may give back more of the same line, not restocked perhaps
            BigDecimal net = Pos.part(Pos.number(of.get("net")), before, before + quantity, all, decimals);
            BigDecimal lineTax = Pos.part(Pos.number(of.get("tax")), before, before + quantity, all, decimals);
            BigDecimal lineDiscount = Pos.number(of.get("unit_price")).multiply(BigDecimal.valueOf(quantity)).subtract(net);
            for (String field : List.of("options", "unit_price", "promotion", "tax_rate")) row.set(field, of.get(field));
            row.set("net", net).set("tax", lineTax).set("discount", lineDiscount);
            if (Pos.blank(row.get("restock"))) row.set("restock", keptInStock(row.getString("item")));
            pieces.add(new Pieces(row.id(), line, before, before + quantity, all, Pos.yes(row.get("restock"))));
            total = total.add(net);
            discount = discount.add(lineDiscount);
            tax = tax.add(lineTax);
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
        sale.set("total", total).set("discount", discount).set("tax", tax);
        return new Filled(original, pieces);
    }

    /** Pieces given back so far, by the row_id of the original's line. */
    private Map<String, Integer> returned(String original) {
        List<Document> earlier = docs.find(Pos.SALE, Map.of("original", original, "docstatus", "1"), MAX_RETURNS);
        if (earlier.size() == MAX_RETURNS) throw DocValidationException.of("pos.return.too-many-returns", "field", "original", "max", MAX_RETURNS);
        Map<String, Integer> pieces = new HashMap<>();
        for (Document r : earlier) {
            for (Document.Row line : r.rows("lines")) pieces.merge(line.getString("original_line"), SaleForm.quantity(line), Integer::sum);
        }
        return pieces;
    }

    /** A bottle can be sold again, a drink made to order cannot. */
    private boolean keptInStock(String item) { return docs.get("Item", item).map(i -> Pos.yes(i.get("stocked"))).orElse(false); }
}
