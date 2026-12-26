package io.astra.apps.pos;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.i18n.Message;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.regex.Pattern;

/**
 * Whether a receipt makes sense in itself. What is refused here is no judgement about prices or stock: a device that
 * works never sends it, and the books could not carry it.
 */
final class SaleForm {

    static final String CASH = "Cash";

    /** Lower case only: the same identifier in capitals would be another document. */
    private static final Pattern UUID_V7 = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    /** A device that lost its clock may say 1970, but no year that times cannot be calculated with. */
    private static final int FIRST_YEAR = 1900;
    private static final int LAST_YEAR = 9999;

    /**
     * The most characters of each text that a device sends and that is not checked otherwise. A till sends 32 for the
     * version of its price book and 36 for a line of the original, and lets a cashier type up to 300 about a buyer.
     */
    private static final Map<String, Integer> RECEIPT_TEXTS = Map.of("price_book", 100, "buyer_name", 500, "buyer_tax_code", 500, "buyer_address", 500, "buyer_email", 500);
    /** One option has at most 61 characters: 2,000 are more than thirty of the longest on one line. */
    private static final Map<String, Integer> LINE_TEXTS = Map.of("options", 2_000, "promotion", 200, "original_line", 100);

    /** Far more parts than anybody pays one receipt in; the till sends one row for each part that was taken. */
    static final int MAX_PAYMENTS = 50;

    private SaleForm() { }

    /** @param user who saw a transfer that is said to have been seen */
    static void check(Document sale, Document shift, String user) {
        List<Message> errors = new ArrayList<>();
        checkTexts(sale, errors);
        checkReceipt(sale, shift, errors);
        if (sale.rows("lines").isEmpty()) errors.add(Message.of("doctype.field.required", "field", "lines"));
        if (PosSaleHook.isReturn(sale)) {
            if (Pos.blank(sale.get("original"))) errors.add(Message.of("doctype.field.required", "field", "original"));
            checkQuantities(sale, Integer.MAX_VALUE, errors);   // what was sold is the limit; it was accepted, so it can go back
        } else {
            if (!Pos.blank(sale.get("original"))) errors.add(Message.of("pos.sale.only-for-returns", "field", "original"));
            // A till cannot price more than the calculator takes, so it never sells more either.
            if (sale.rows("lines").size() > MenuPriceBook.MAX_LINES) {
                errors.add(Message.of("pos.sale.lines-too-many", "field", "lines", "max", MenuPriceBook.MAX_LINES));
            }
            checkQuantities(sale, MenuPriceBook.MAX_QUANTITY, errors);
            checkAmounts(sale, errors);
        }
        checkPayments(sale, shift, user, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /** Fields that this server does not have are simply not there. */
    private static void checkTexts(Document sale, List<Message> errors) {
        RECEIPT_TEXTS.forEach((field, max) -> Pos.checkLength(field, sale.get(field), max, errors));
        int i = 0;
        for (Document.Row line : sale.rows("lines")) {
            String at = "lines[" + i++ + "].";
            LINE_TEXTS.forEach((field, max) -> Pos.checkLength(at + field, line.get(field), max, errors));
        }
    }

    private static void checkReceipt(Document sale, Document shift, List<Message> errors) {
        String id = sale.getString("receipt_id");
        if (id == null || !UUID_V7.matcher(id).matches()) errors.add(Message.of("pos.sale.receipt-id-invalid", "field", "receipt_id"));
        else if (sale.name() != null && !sale.name().equals(id)) errors.add(Message.of("pos.sale.receipt-id-fixed", "field", "receipt_id"));
        String start = ReceiptNumber.start(shift.getString("register"), LocalDate.parse(shift.getString("business_date")));
        OptionalInt counter = ReceiptNumber.counter(sale.getString("receipt_number"), start);
        int last = Pos.number(shift.get("first_counter")).intValueExact() + ReceiptNumber.MOST_A_SHIFT;
        if (counter.isEmpty()) {
            errors.add(Message.of("pos.sale.receipt-number-invalid", "field", "receipt_number", "example", start + "0001"));
        } else if (counter.getAsInt() > last) {
            errors.add(Message.of("pos.sale.receipt-number-too-high", "field", "receipt_number", "last", String.valueOf(last)));
        }
        if (Pos.blank(sale.get("device_time"))) errors.add(Message.of("doctype.field.required", "field", "device_time"));
        else {
            int year = OffsetDateTime.parse(sale.getString("device_time")).getYear();
            if (year < FIRST_YEAR || year > LAST_YEAR) errors.add(Message.of("pos.sale.device-time-invalid", "field", "device_time"));
        }
    }

    private static void checkQuantities(Document sale, int max, List<Message> errors) {
        int i = 0;
        for (Document.Row line : sale.rows("lines")) {
            String field = "lines[" + i++ + "].quantity";
            BigDecimal quantity = Pos.number(line.get("quantity"));
            if (quantity == null || quantity.signum() <= 0 || quantity.compareTo(BigDecimal.valueOf(max)) > 0) {
                errors.add(Message.of("pos.sale.quantity-invalid", "field", field, "max", max));
            }
        }
    }

    /** The lines of a sale, which the device calculated: they must add up, whether or not they are what the price book says. */
    private static void checkAmounts(Document sale, List<Message> errors) {
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal discount = BigDecimal.ZERO;
        BigDecimal tax = BigDecimal.ZERO;
        int before = errors.size();
        int i = 0;
        for (Document.Row line : sale.rows("lines")) {
            String at = "lines[" + i++ + "].";
            for (String field : List.of("original_line", "restock")) {
                if (!Pos.blank(line.get(field))) errors.add(Message.of("pos.sale.only-for-returns", "field", at + field));
            }
            for (String field : List.of("discount", "tax")) if (Pos.blank(line.get(field))) line.set(field, 0);
            int problems = errors.size();
            for (String field : List.of("unit_price", "discount", "net", "tax")) {
                BigDecimal amount = Pos.number(line.get(field));
                if (amount == null) errors.add(Message.of("doctype.field.required", "field", at + field));
                else if (amount.signum() < 0) errors.add(Message.of("pos.sale.amount-negative", "field", at + field));
            }
            if (errors.size() > problems || before > 0) continue;
            BigDecimal net = Pos.number(line.get("net"));
            BigDecimal lineTax = Pos.number(line.get("tax"));
            BigDecimal lineDiscount = Pos.number(line.get("discount"));
            BigDecimal expected = Pos.number(line.get("unit_price")).multiply(Pos.number(line.get("quantity"))).subtract(lineDiscount);
            if (net.compareTo(expected) != 0) errors.add(Message.of("pos.sale.line-differs", "field", at + "net", "expected", expected));
            if (lineTax.compareTo(net) > 0) errors.add(Message.of("pos.sale.tax-too-high", "field", at + "tax"));
            total = total.add(net);
            discount = discount.add(lineDiscount);
            tax = tax.add(lineTax);
        }
        if (Pos.blank(sale.get("total"))) errors.add(Message.of("doctype.field.required", "field", "total"));
        if (!errors.isEmpty()) return;
        if (Pos.number(sale.get("total")).compareTo(total) != 0) errors.add(Message.of("pos.sale.total-differs", "field", "total", "expected", total));
        sale.set("discount", discount);
        sale.set("tax", tax);
    }

    private static void checkPayments(Document sale, Document shift, String user, List<Message> errors) {
        if (sale.rows("payments").size() > MAX_PAYMENTS) {
            errors.add(Message.of("pos.payment.too-many", "field", "payments", "max", MAX_PAYMENTS));
            return;
        }
        int i = 0;
        for (Document.Row payment : sale.rows("payments")) {
            String at = "payments[" + i++ + "].";
            String method = payment.getString("method");
            BigDecimal amount = Pos.number(payment.get("amount"));
            BigDecimal tendered = Pos.number(payment.get("tendered"));
            boolean cash = CASH.equals(method);
            if (!Pos.yes(cash ? shift.get("takes_cash") : "VietQR".equals(method) ? shift.get("takes_vietqr") : null)) {
                errors.add(Message.of("pos.payment.method-not-taken", "field", at + "method", "method", method));
            }
            if (amount == null || amount.signum() <= 0) {
                errors.add(Message.of("pos.payment.amount-invalid", "field", at + "amount"));
                continue;
            }
            if (tendered != null && (!cash || PosSaleHook.isReturn(sale))) {
                errors.add(Message.of("pos.payment.change-only-from-cash", "field", at + "tendered"));
            } else if (tendered != null && tendered.compareTo(amount) < 0) {
                errors.add(Message.of("pos.payment.tendered-too-little", "field", at + "tendered", "amount", amount));
            }
            payment.set("change", tendered == null ? null : tendered.subtract(amount));
            if (!cash && !Pos.yes(payment.get("confirmed"))) errors.add(Message.of("pos.payment.not-confirmed", "field", at + "confirmed"));
            payment.set("confirmed_by", cash ? null : user);
        }
    }

    /** The payments are exactly the total. A draft may still wait for them. */
    static void requirePaid(Document sale) {
        BigDecimal paid = sale.rows("payments").stream().map(p -> Pos.number(p.get("amount"))).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal total = Pos.number(sale.get("total"));
        if (paid.compareTo(total) != 0) throw DocValidationException.of("pos.payment.total-differs", "field", "payments", "paid", paid, "total", total);
    }

    /** The line as a price book knows it. */
    static Cart.Line cartLine(Document.Row line) {
        List<String> options = Pos.blank(line.get("options")) ? List.of()
                : Arrays.stream(line.getString("options").split(",")).map(String::strip).filter(o -> !o.isEmpty()).toList();
        return new Cart.Line(line.id(), line.getString("item"), quantity(line), options);
    }

    static int quantity(Document.Row line) { return Pos.number(line.get("quantity")).intValueExact(); }
}
