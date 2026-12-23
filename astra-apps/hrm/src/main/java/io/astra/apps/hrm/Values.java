package io.astra.apps.hrm;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.money.Money;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;

/** Reading document values: JSON numbers arrive as Integer, Long, Double or String, dates as ISO strings. */
final class Values {

    private Values() { }

    static double number(Object v) {
        if (v == null) return 0;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(v.toString().trim());
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    /** An amount in {@code currency}, rounded to what it can express (whole đồng for VND); empty is zero. */
    static Money money(Object v, Currency currency) {
        try {
            return Money.rounded(v == null || v.toString().isBlank() ? BigDecimal.ZERO : new BigDecimal(v.toString().trim()), currency);
        } catch (NumberFormatException e) {
            throw DocValidationException.of("hrm.amount.invalid", "value", v);
        }
    }

    /** A document's Currency field in its own currency. */
    static Money money(Document doc, String field) { return money(doc.get(field), doc.currencyOf(field)); }

    /** An amount as a JSON number: whole for currencies without decimals, like every VND amount, else with them. */
    static Number json(Money m) {
        return m.currency().getDefaultFractionDigits() == 0 ? (Number) m.minorUnits() : m.amount();
    }

    /** A Date field, or null when empty; rejects anything that is not {@code yyyy-MM-dd}. */
    static LocalDate date(Document doc, String field) {
        String v = doc.getString(field);
        if (v == null || v.isBlank()) return null;
        try {
            return LocalDate.parse(v.length() > 10 ? v.substring(0, 10) : v);
        } catch (DateTimeParseException e) {
            throw DocValidationException.of("hrm.field.not-a-date", "field", field, "value", v);
        }
    }

    static LocalDate requireDate(Document doc, String field) {
        LocalDate d = date(doc, field);
        if (d == null) throw DocValidationException.of("hrm.field.required", "field", field);
        return d;
    }

    /** Monday to Saturday: the six-day week common at Vietnamese couriers. Public holidays are not modelled. */
    static boolean workingDay(LocalDate d) {
        return d.getDayOfWeek() != DayOfWeek.SUNDAY;
    }

    static int workingDays(LocalDate from, LocalDate to) {
        int n = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) if (workingDay(d)) n++;
        return n;
    }

    /** The {@code yyyy-MM} keys a period spans, matching the projected {@code month} fields. */
    static List<String> months(LocalDate start, LocalDate end) {
        List<String> out = new ArrayList<>();
        for (YearMonth m = YearMonth.from(start); !m.isAfter(YearMonth.from(end)); m = m.plusMonths(1)) out.add(m.toString());
        return out;
    }

    static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    static String plain(Money v) { return plain(v.amount()); }

    static String plain(double v) {
        return plain(BigDecimal.valueOf(v));
    }

    /** Rows of a JSON child-table field: a list of objects, each with a non-blank {@code component}. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows(Document doc, String field) {
        Object v = doc.get(field);
        if (v == null) return List.of();
        if (!(v instanceof List<?> list)) throw DocValidationException.of("hrm.field.not-rows", "field", field);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object row : list) {
            if (!(row instanceof Map<?, ?> m) || m.get("component") == null || m.get("component").toString().isBlank()) {
                throw DocValidationException.of("hrm.field.row-component", "field", field);
            }
            out.add((Map<String, Object>) m);
        }
        return out;
    }
}
