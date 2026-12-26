package io.astra.doctype.store;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.i18n.Message;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Datetime values as text. Stored ones always say their offset, so they mean one instant: what a caller writes without
 * one is the tenant's local time. Values stored before that rule have no offset and are UTC, as they always were read.
 */
public final class Datetimes {

    private Datetimes() { }

    /** Rewrites the Datetime fields a caller wrote to ISO-8601 with an offset; refuses what is not a date-time. */
    static void normalise(DocTypeDefinition def, Map<String, Object> input, Supplier<ZoneId> zone) {
        List<Message> errors = new ArrayList<>();
        normalise(def, input, zone, "", errors);
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    /** @param at what goes before a field's name in an error, such as {@code lines[2].} for a row */
    static void normalise(DocTypeDefinition def, Map<String, Object> input, Supplier<ZoneId> zone, String at, List<Message> errors) {
        for (FieldDefinition f : def.fields()) {
            Object value = input.get(f.name());
            if (f.type() != FieldType.DATETIME || value == null || value.toString().isBlank()) continue;
            try {
                input.put(f.name(), text(parse(value.toString(), zone.get())));
            } catch (DateTimeException e) {
                errors.add(Message.of("doctype.field.not-a-datetime", "field", at + f.name(), "value", value));
            }
        }
    }

    /** A date-time, or a date for its first moment; without an offset it is local time in {@code zone}. */
    static OffsetDateTime parse(String raw, ZoneId zone) {
        String text = raw.trim();
        if (text.length() == 10) return LocalDate.parse(text).atStartOfDay(zone).toOffsetDateTime();
        DateTimeFormatter iso = DateTimeFormatter.ISO_DATE_TIME;
        return iso.parseBest(text, OffsetDateTime::from, LocalDateTime::from) instanceof LocalDateTime local
                ? local.atZone(zone).toOffsetDateTime() : OffsetDateTime.parse(text);
    }

    static String text(OffsetDateTime t) { return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(t); }

    /** A stored value with its offset said: text from before that rule is UTC. Other text is returned as it is. */
    public static Object explicit(Object stored) {
        try {
            OffsetDateTime.parse(stored.toString().trim());
            return stored;
        } catch (DateTimeException noOffset) {
            return shown(stored, ZoneOffset.UTC).<Object>map(t -> t).orElse(stored);
        }
    }

    /** A stored value shown in {@code zone}: the same instant. Empty for old text that is not a date-time. */
    public static Optional<String> shown(Object stored, ZoneId zone) {
        try {
            return Optional.of(text(parse(stored.toString(), ZoneOffset.UTC).atZoneSameInstant(zone).toOffsetDateTime()));
        } catch (DateTimeException e) {
            return Optional.empty();
        }
    }
}
