package io.astra.doctype.store;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * What Check, Int and Float fields hold, so that hooks and SQL read one value the same way: a JSON boolean, a JSON whole
 * number in the range of a long, and a finite decimal, which may also be text because a JSON number loses digits beyond a
 * double. An empty field holds null or blank text. No text in any field may contain U+0000, which jsonb cannot store.
 */
public final class TypedValues {

    /** As in {@code numeric} of PostgreSQL, without the surrounding spaces, NaN and infinities that Java or SQL alone would take. */
    private static final Pattern DECIMAL = Pattern.compile("[+-]?([0-9]+(\\.[0-9]*)?|\\.[0-9]+)([eE][+-]?[0-9]+)?");

    /** Longer than any number within the limits needs to be; parsing takes time that grows with the square of the length. */
    private static final int MAX_LENGTH = 128;

    /** Far below what a computed double leaves behind (1e-17 instead of 0), and still short when written out. */
    static final int MAX_DECIMALS = 100;

    private static final String OUT_OF_RANGE = "doctype.field.number-out-of-range";

    private TypedValues() { }

    /** Refuses a default that the field itself would refuse. */
    public static void requireDefault(String field, FieldType type, Object value) {
        Message problem = problem(field, type, value);
        if (problem != null) throw new InvalidArgumentException(problem);
    }

    /**
     * The wrong values that a stored document already holds, by place. They were accepted before values were checked, so
     * they may stay as they are; a row is recognised by its {@code row_id}, wherever it is in the list.
     */
    static Map<String, Object> wrong(DocTypeDefinition def, Map<String, Object> data, Function<String, DocTypeDefinition> children) {
        Map<String, Object> out = new HashMap<>();
        visit(def, data, children, (place, value, problem) -> {
            out.put(place, value);
            return value;
        });
        return out;
    }

    /** As {@link #check(DocTypeDefinition, Map, Function, Supplier, List)}, throwing what it finds. */
    static void check(DocTypeDefinition def, Map<String, Object> data, Function<String, DocTypeDefinition> children, Supplier<Map<String, Object>> before) {
        List<Message> errors = new ArrayList<>();
        check(def, data, children, before, errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /**
     * Reports wrong values in the fields of a document and in its rows, except those that are in {@code before} unchanged,
     * and one problem for a field at most: {@code errors} may already say what else is wrong with it. An unchanged number
     * is put back as it is stored, so that the digits a browser rounded away are not lost.
     *
     * @param before {@link #wrong} of the stored document; only asked for when something is wrong
     */
    static void check(DocTypeDefinition def, Map<String, Object> data, Function<String, DocTypeDefinition> children,
                      Supplier<Map<String, Object>> before, List<Message> errors) {
        visit(def, data, children, (place, value, problem) -> {
            Map<String, Object> known = before.get();
            if (known.containsKey(place) && unchanged(value, known.get(place))) return known.get(place);
            if (errors.stream().noneMatch(e -> Objects.equals(e.field(), problem.field()))) errors.add(problem);
            return value;
        });
    }

    /**
     * Whether a caller sent back what it read. Numbers are compared as doubles, because that is what a browser makes of
     * them: it returns 123456789012345678 as 123456789012345680.
     */
    static boolean unchanged(Object given, Object stored) {
        if (Objects.equals(given, stored)) return true;
        return given instanceof Number a && stored instanceof Number b && Double.isFinite(a.doubleValue()) && a.doubleValue() == b.doubleValue();
    }

    /**
     * The spellings under which a field may store the value of an equality filter; refuses a value the field cannot hold.
     * The first is how it is stored now. The others are from before values were checked: the text as the filter has it
     * ("yes" in a Check field), and a whole number with a fraction (3.0).
     */
    static Set<String> filter(FieldDefinition f, String raw) {
        String text = raw.trim();
        if (text.isEmpty()) return Set.of(raw);
        Set<String> spellings = new LinkedHashSet<>();
        String now = spelling(f, text, raw);
        spellings.add(now);
        if (f.type() == FieldType.INT) spellings.add(now + ".0");
        if (f.type() == FieldType.INT || f.type() == FieldType.CHECK) spellings.add(text);
        return spellings;
    }

    private static String spelling(FieldDefinition f, String text, String raw) {
        try {
            return switch (f.type()) {
                case CHECK -> String.valueOf(bool(text));
                case INT -> String.valueOf(decimal(text).longValueExact());
                case FLOAT -> {
                    if (outOfRange(decimal(text))) throw new ArithmeticException("out of range");
                    yield text;
                }
                default -> raw;
            };
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw DocValidationException.of("doctype.filter.wrong-type", "field", f.name(), "type", f.type().name().toLowerCase(Locale.ROOT), "value", raw);
        }
    }

    /** A Check value in a query parameter, which is text and so may be spelled in more ways than a stored one. */
    static boolean bool(String text) {
        return switch (text.toLowerCase(Locale.ROOT)) {
            case "1", "true", "yes" -> true;
            case "0", "false", "no" -> false;
            default -> throw new IllegalArgumentException(text);
        };
    }

    @FunctionalInterface
    private interface Finding {
        /** Returns what the field is to hold: {@code value}, or another in its place. */
        Object of(String place, Object value, Message problem);
    }

    private static void visit(DocTypeDefinition def, Map<String, Object> data, Function<String, DocTypeDefinition> children, Finding finding) {
        fields(def, data, "", "", finding);
        for (FieldDefinition table : def.tables()) {
            if (!(data.get(table.name()) instanceof List<?> rows)) continue;
            DocTypeDefinition child = children.apply(table.options().getFirst());
            for (int i = 0; i < rows.size(); i++) {
                if (!(rows.get(i) instanceof Map<?, ?> row)) continue;
                @SuppressWarnings("unchecked") Map<String, Object> cells = (Map<String, Object>) row;
                fields(child, cells, ChildRows.at(table, i), table.name() + "/" + cells.get(DocTypeDefinition.ROW_ID) + "/", finding);
            }
        }
    }

    /**
     * Values stay as they were given, with one exception: a whole number written with a fraction or an exponent (3.0, 1e3)
     * becomes a plain one in an Int field, because PostgreSQL cannot cast '3.0' to bigint and a filter on 3 would miss it.
     */
    private static void fields(DocTypeDefinition def, Map<String, Object> data, String at, String place, Finding finding) {
        for (FieldDefinition f : def.fields()) {
            Object value = data.get(f.name());
            Message problem = problem(at + f.name(), f.type(), value);
            if (problem != null) {
                Object kept = finding.of(place + f.name(), value, problem);
                if (kept != value) data.put(f.name(), kept);
            } else if (f.type() == FieldType.INT && (value instanceof Double || value instanceof Float || value instanceof BigDecimal)) {
                data.put(f.name(), decimal(value.toString()).longValueExact());
            }
        }
        data.forEach((name, value) -> {
            if (def.field(name).filter(f -> f.type() == FieldType.TABLE).isPresent() && value instanceof List<?>) return;   // its rows are visited
            if (Document.TRANSLATIONS.equals(name) && value instanceof Map<?, ?> languages) {
                languages.values().forEach(texts -> {
                    if (texts instanceof Map<?, ?> byField) byField.forEach((field, text) -> nulCharacter(at + field, place + name + "/" + field, text, finding));
                });
            } else {
                nulCharacter(at + name, place + name, value, finding);
            }
        });
    }

    private static void nulCharacter(String field, String place, Object value, Finding finding) {
        if (hasNul(value)) finding.of(place, value, Message.of("doctype.field.null-character", "field", field));
    }

    private static boolean hasNul(Object value) {
        if (value instanceof String s) return s.indexOf('\0') >= 0;
        if (value instanceof Map<?, ?> map) return map.entrySet().stream().anyMatch(e -> hasNul(e.getKey()) || hasNul(e.getValue()));
        return value instanceof Collection<?> list && list.stream().anyMatch(TypedValues::hasNul);
    }

    /** What is wrong with a value, or null. */
    private static Message problem(String field, FieldType type, Object value) {
        if (value == null || value instanceof String s && s.isBlank()) return null;
        String code = switch (type) {
            case CHECK -> value instanceof Boolean ? null : "doctype.field.not-a-boolean";
            case INT -> value instanceof Number && whole(value.toString()) ? null : "doctype.field.not-an-integer";
            case FLOAT -> notADecimal(value);
            default -> null;
        };
        if (code == null) return null;
        return code.equals(OUT_OF_RANGE)
                ? Message.of(code, "field", field, "value", value, "digits", DocumentValidator.MAX_AMOUNT_DIGITS, "decimals", MAX_DECIMALS)
                : Message.of(code, "field", field, "value", value);
    }

    private static boolean whole(String text) {
        try {
            decimal(text).longValueExact();   // compares precision and scale before it writes the number out
            return true;
        } catch (NumberFormatException | ArithmeticException e) {
            return false;
        }
    }

    private static String notADecimal(Object value) {
        if (!(value instanceof Number) && !(value instanceof String)) return "doctype.field.not-a-number";
        try {
            return outOfRange(decimal(value.toString())) ? OUT_OF_RANGE : null;
        } catch (NumberFormatException e) {
            return "doctype.field.not-a-number";
        }
    }

    private static BigDecimal decimal(String text) {
        if (text.length() > MAX_LENGTH || !DECIMAL.matcher(text).matches()) throw new NumberFormatException();
        return new BigDecimal(text);
    }

    /** Decided on precision and scale alone: 1e60000000 is short to send and takes a gigabyte to write out. */
    private static boolean outOfRange(BigDecimal n) {
        return (long) n.precision() - n.scale() > DocumentValidator.MAX_AMOUNT_DIGITS || n.scale() > MAX_DECIMALS;
    }
}
