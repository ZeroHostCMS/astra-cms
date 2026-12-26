package io.astra.doctype.privacy;

import io.astra.doctype.registry.DocTypeOverlays;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Masks fields declared {@code pii: true} before data leaves for an AI model (PDPL 91/2025/QH15, GDPR
 * data minimisation). Documents are recognised as maps carrying {@code doctype} and {@code data}.
 * A field the DocType does not declare, such as one of an overlay since removed, is masked too: nothing says it is safe.
 * Phone numbers keep their last three digits; other text keeps the first letter of each word.
 */
@ApplicationScoped
public class PiiMasking {

    @Inject DocTypeOverlays doctypes;

    public Object mask(Object value) {
        if (value instanceof List<?> list) return list.stream().map(this::mask).toList();
        if (!(value instanceof Map<?, ?> map)) return value;
        Map<String, Object> out = new LinkedHashMap<>();
        map.forEach((k, v) -> out.put(String.valueOf(k), mask(v)));
        if (out.get("doctype") instanceof String doctype && out.get("data") instanceof Map<?, ?> data) {
            DocTypeDefinition def = doctypes.effective(doctype);
            Map<String, Object> masked = new LinkedHashMap<>();
            data.forEach((k, v) -> masked.put(String.valueOf(k), Document.TRANSLATIONS.equals(k) ? maskTranslations(def, v)
                    : maskField(def, String.valueOf(k), v)));
            out.put("data", masked);
            if (out.containsKey("translations")) out.put("translations", maskTranslations(def, out.get("translations")));
        }
        return out;
    }

    /** As {@link #mask}, for one document. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> maskDocument(Map<String, Object> document) { return (Map<String, Object>) mask(document); }

    /** One flat row with the fields of {@code doctype} as columns; other columns stay, because the server chose them. */
    public Map<String, Object> maskRow(String doctype, Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>(row);
        for (String field : piiFields(doctypes.effective(doctype))) out.computeIfPresent(field, (k, v) -> maskValue(v));
        return out;
    }

    /** A field's value: masked when it is personal, and row by row when it is a table. */
    private Object maskField(DocTypeDefinition def, String field, Object value) {
        if (isPii(def, field)) return maskValue(value);
        FieldDefinition table = def.field(field).filter(f -> f.type() == FieldType.TABLE).orElse(null);
        if (table == null || !(value instanceof List<?> rows)) return value;
        DocTypeDefinition child = doctypes.effective(table.options().getFirst());
        return rows.stream().map(row -> {
            if (!(row instanceof Map<?, ?> cells)) return row;
            Map<String, Object> masked = new LinkedHashMap<>();
            cells.forEach((k, v) -> masked.put(String.valueOf(k), !DocTypeDefinition.ROW_ID.equals(k) && isPii(child, String.valueOf(k)) ? maskValue(v) : v));
            return masked;
        }).toList();
    }

    /** Language → field → text: a personal field is personal in every language. */
    private static Object maskTranslations(DocTypeDefinition def, Object translations) {
        if (!(translations instanceof Map<?, ?> languages)) return translations;
        Map<String, Object> out = new LinkedHashMap<>();
        languages.forEach((language, texts) -> {
            Map<String, Object> masked = new LinkedHashMap<>();
            if (texts instanceof Map<?, ?> fields) {
                fields.forEach((k, v) -> masked.put(String.valueOf(k), isPii(def, String.valueOf(k)) ? maskValue(v) : v));
            }
            out.put(String.valueOf(language), masked);
        });
        return out;
    }

    /**
     * Refuses a filter on a personal field. Whoever sees such a field masked could otherwise try values until a document
     * is found, and so learn what the mask hides.
     */
    public void requireNoPersonalFilter(String doctype, Set<String> filters) {
        for (String field : piiFields(doctypes.effective(doctype))) {   // a range is written field__gt
            if (filters.stream().anyMatch(f -> f.equals(field) || f.startsWith(field + "__"))) throw new LocalizedException(403, Message.of("permission.personal-filter", "doctype", doctype, "field", field));
        }
    }

    /**
     * A change without the personal fields that hold only what the mask made of the stored value: whoever read them masked
     * and sends the whole document back must not write the asterisks over the real value.
     */
    public void dropMasked(Document stored, Map<String, Object> patch) {
        DocTypeDefinition def = doctypes.effective(stored.doctype());
        for (FieldDefinition field : def.fields()) {
            String name = field.name();
            if (field.pii()) {
                Set<Object> masks = masks(stored, name);
                if (masks.contains(patch.get(name))) patch.remove(name);
                if (patch.get("translations") instanceof Map<?, ?> languages) patch.put("translations", withoutMasked(languages, name, masks));
            } else if (field.type() == FieldType.TABLE && patch.get(name) instanceof List<?> rows) {
                patch.put(name, rows.stream().map(row -> unmasked(doctypes.effective(field.options().getFirst()), stored.rows(name), row)).toList());
            }
        }
    }

    /** What the mask makes of a field in any language. */
    private static Set<Object> masks(Document stored, String field) {
        Set<Object> out = new HashSet<>();
        if (stored.get(field) != null) out.add(maskValue(stored.get(field)));
        if (stored.get(Document.TRANSLATIONS) instanceof Map<?, ?> languages) {
            languages.values().forEach(texts -> {
                if (texts instanceof Map<?, ?> fields && fields.get(field) != null) out.add(maskValue(fields.get(field)));
            });
        }
        return out;
    }

    private static Map<String, Object> withoutMasked(Map<?, ?> languages, String field, Set<Object> masks) {
        Map<String, Object> out = new LinkedHashMap<>();
        languages.forEach((language, texts) -> {
            Object kept = texts;
            if (texts instanceof Map<?, ?> fields && masks.contains(fields.get(field))) {
                kept = new LinkedHashMap<>(fields);
                ((Map<?, ?>) kept).remove(field);
            }
            out.put(String.valueOf(language), kept);
        });
        return out;
    }

    /** A row replaces the stored one with its identifier, so a masked cell gets its stored value back instead of being left out. */
    private static Object unmasked(DocTypeDefinition child, List<Document.Row> stored, Object row) {
        if (!(row instanceof Map<?, ?> cells) || cells.get(DocTypeDefinition.ROW_ID) == null) return row;
        Document.Row before = stored.stream().filter(r -> cells.get(DocTypeDefinition.ROW_ID).equals(r.id())).findFirst().orElse(null);
        if (before == null) return row;
        Map<String, Object> out = new LinkedHashMap<>();
        cells.forEach((k, v) -> out.put(String.valueOf(k), v));
        for (FieldDefinition f : child.fields()) {
            Object value = before.get(f.name());
            if (f.pii() && value != null && maskValue(value).equals(out.get(f.name()))) out.put(f.name(), value);
        }
        return out;
    }

    /** Field names that this DocType marks as personal data. */
    public List<String> piiFields(DocTypeDefinition def) {
        List<String> out = new ArrayList<>();
        for (FieldDefinition f : def.fields()) if (f.pii()) out.add(f.name());
        return out;
    }

    private static boolean isPii(DocTypeDefinition def, String field) {
        return def.field(field).map(FieldDefinition::pii).orElse(true);
    }

    static Object maskValue(Object v) {
        if (v == null) return null;
        if (v instanceof Collection<?> || v instanceof Map<?, ?>) return "***";
        String s = v.toString();
        String digits = s.replaceAll("\\D", "");
        if (digits.length() >= 8 && digits.length() >= s.replaceAll("\\s", "").length() - 2) {
            return "*".repeat(digits.length() - 3) + digits.substring(digits.length() - 3);
        }
        return Arrays.stream(s.trim().split("\\s+"))
                .map(w -> w.isEmpty() ? w : w.substring(0, w.offsetByCodePoints(0, 1)) + "***")
                .collect(Collectors.joining(" "));
    }
}
