package io.astra.ai;

import io.astra.doctype.registry.DocTypeOverlays;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
