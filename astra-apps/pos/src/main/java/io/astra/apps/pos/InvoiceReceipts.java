package io.astra.apps.pos;

import io.astra.spi.doc.Document;
import io.astra.spi.doc.DocumentService;
import io.astra.spi.integration.RetailInvoiceProvider.Buyer;
import io.astra.spi.integration.RetailInvoiceProvider.Line;
import io.astra.spi.integration.RetailInvoiceProvider.Payment;
import io.astra.spi.integration.RetailInvoiceProvider.Receipt;
import io.astra.spi.integration.RetailInvoiceProvider.Seller;
import io.astra.spi.integration.RetailInvoiceProvider.Store;
import io.astra.spi.integration.RetailInvoiceProvider.TaxMethod;
import io.astra.spi.money.Money;
import io.astra.spi.time.BusinessClock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Puts together what a provider is told about a receipt. Amounts and rates are copied from the receipt. Names of the
 * company, the store and the goods are those of today: the seller corrects them there when an invoice is refused.
 */
@ApplicationScoped
class InvoiceReceipts {

    /** As for a sale that is flagged because of its device's clock. */
    private static final Duration CLOCKS_MAY_DIFFER = Duration.ofMinutes(10);

    @Inject DocumentService docs;
    @Inject BusinessClock clock;

    /** Who issues invoices; empty until somebody has entered the company. */
    Optional<Seller> seller() {
        return docs.get("Company", "company").map(c -> new Seller(c.getString("legal_name"), c.getString("tax_code"), c.getString("address")));
    }

    /** How the company pays VAT today. */
    TaxMethod taxMethod() { return docs.get("Company", "company").map(c -> method(c.getString("tax_method"))).orElse(TaxMethod.DEDUCTION); }

    private static TaxMethod method(String said) { return "Direct".equals(said) ? TaxMethod.DIRECT : TaxMethod.DEDUCTION; }

    /**
     * @param invoice of this receipt
     * @param buyer   the invoice that names the buyer: the same one, or for a return that of the original
     * @param destination where the provider said that it will go
     */
    Receipt of(Document sale, Document invoice, Document buyer, Seller seller, String destination) {
        List<Document.Row> rows = sale.rows("lines");
        Map<String, Document> items = docs.getAll("Item", rows.stream().map(r -> r.getString("item")).distinct().toList());
        Map<String, Document> units = docs.getAll("UoM", items.values().stream().map(i -> i.getString("stock_unit")).distinct().toList());
        Map<String, String> options = options(rows);
        List<Line> lines = new ArrayList<>();
        for (Document.Row row : rows) {
            Document item = items.get(row.getString("item"));
            Document unit = item == null ? null : units.get(item.getString("stock_unit"));
            lines.add(new Line(row.getString("item"), description(row, item, options), Pos.number(row.get("quantity")),
                    unit == null ? null : unit.getString("title"), amount(row.money("unit_price")), amount(row.money("discount")), amount(row.money("net")),
                    Pos.number(row.get("tax_rate")), amount(row.money("tax"))));
        }
        Document store = docs.get("Store", sale.getString("store")).orElseThrow();
        return new Receipt(sale.name(), sale.getString("printed_number"), time(sale), Pos.blank(invoice.get("invoice_date")) ? null : LocalDate.parse(invoice.getString("invoice_date")), seller,
                new Store(store.name(), store.getString("title"), store.getString("address")), sale.getString("register"), buyer(buyer),
                sale.currencyOf("total").getCurrencyCode(), method(invoice.getString("tax_method")),
                lines, amount(sale.money("discount")), amount(sale.money("total")), amount(sale.money("tax")),
                sale.rows("payments").stream().map(p -> new Payment(p.getString("method"), amount(p.money("amount")))).toList(), false, destination);
    }

    /**
     * When the sale was made: as the device says, which has taken the known error of its clock off already. A receipt may arrive
     * days later, but it was made neither after it arrived nor before its shift was opened. Then nobody knows the right time. The
     * one of its arrival is the best there is, as long as it arrived on the day of business that it belongs to. When it arrived on
     * another one, the invoice must not take that date by itself, so it gets the time at which the shift of that day was opened.
     */
    private OffsetDateTime time(Document sale) {
        OffsetDateTime made = OffsetDateTime.parse(sale.getString("device_time"));
        OffsetDateTime received = OffsetDateTime.parse(sale.getString("received_at"));
        OffsetDateTime opened = OffsetDateTime.parse(docs.get(Pos.SHIFT, sale.getString("shift")).orElseThrow().getString("opened_at"));
        if (!made.isAfter(received.plus(CLOCKS_MAY_DIFFER)) && !made.isBefore(opened.minus(CLOCKS_MAY_DIFFER))) return made;
        return clock.dateOf(received.toInstant()).equals(LocalDate.parse(sale.getString("business_date"))) ? received : opened;
    }

    private static Buyer buyer(Document invoice) {
        if (PosInvoiceHook.BUYER.stream().allMatch(f -> Pos.blank(invoice.get(f)))) return null;
        return new Buyer(said(invoice, "buyer_name"), said(invoice, "buyer_tax_code"), said(invoice, "buyer_address"), said(invoice, "buyer_email"));
    }

    private static String said(Document invoice, String field) { return Pos.blank(invoice.get(field)) ? null : invoice.getString(field).strip(); }

    /** The names of the options in the rows, by the way a receipt writes them. */
    private Map<String, String> options(List<Document.Row> rows) {
        List<String> groups = rows.stream().flatMap(r -> chosen(r).stream()).map(o -> o.split(MenuPriceBook.SEPARATOR, 2)[0]).distinct().toList();
        return docs.getAll("ModifierGroup", groups).values().stream()
                .flatMap(g -> g.rows("options").stream().map(o -> Map.entry(g.name() + MenuPriceBook.SEPARATOR + o.getString("code"), o.getString("title"))))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a));
    }

    private static String description(Document.Row row, Document item, Map<String, String> options) {
        String title = item == null ? row.getString("item") : item.getString("title");
        List<String> chosen = chosen(row).stream().map(o -> options.getOrDefault(o, o)).toList();
        return chosen.isEmpty() ? title : title + " (" + String.join(", ", chosen) + ")";
    }

    private static List<String> chosen(Document.Row row) {
        if (Pos.blank(row.get("options"))) return List.of();
        return Arrays.stream(row.getString("options").split(",")).map(String::strip).filter(o -> !o.isEmpty()).toList();
    }

    private static long amount(Money money) { return money == null ? 0 : money.minorUnits(); }
}
