package io.astra.doctype.registry;

import com.fasterxml.jackson.databind.JsonNode;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.DocTypeDefinition.FieldTranslation;
import io.astra.spi.doctype.DocTypeDefinition.Translation;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;

import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Applies a tenant overlay to an app's DocType. An overlay may add fields and adjust a field's label,
 * required flag, Select options, default and list visibility. It may not remove or retype fields, so
 * documents written before the overlay stay valid and the app's own code keeps working:
 * <pre>
 * doctype: CustomerOrder
 * fields:
 *   add:    [ { name: tax_code, type: Data, label: "Mã số thuế" } ]
 *   modify: [ { name: zone, options: [Same city, Domestic, Remote, Island] } ]
 * translations:
 *   vi: { fields: { zone: { options: { Island: Hải đảo } } } }
 * </pre>
 *
 * <p>{@code translations} has the same form as in a DocType and wins over the app's. A plain {@code label} is in the
 * tenant's default language: a caller asking for another language still reads the app's label in that language.
 */
public final class Overlays {

    private static final Set<String> MODIFIABLE = Set.of("name", "label", "required", "options", "default", "in-list");

    private Overlays() { }

    /** Returns the effective DocType; throws {@link IllegalArgumentException} with a readable reason for a bad overlay. */
    public static DocTypeDefinition apply(DocTypeDefinition base, String yaml, Locale defaultLocale) {
        return apply(base, yaml, defaultLocale, e -> { throw e; });
    }

    /**
     * As {@link #apply(DocTypeDefinition, String, Locale)}, but a default that its field would refuse is reported to
     * {@code wrongDefault} and left out: an added field then has none and a modified one keeps the app's. The rest of the
     * overlay still applies, because documents hold its fields.
     */
    static DocTypeDefinition apply(DocTypeDefinition base, String yaml, Locale defaultLocale, Consumer<InvalidArgumentException> wrongDefault) {
        JsonNode root;
        try {
            root = DocTypeLoader.yaml(yaml);
        } catch (IOException e) {
            throw new InvalidArgumentException(Message.of("overlay.yaml.invalid", "cause", e.getMessage().lines().findFirst().orElse("")));
        }
        if (root == null || !root.isObject()) throw new InvalidArgumentException(Message.of("overlay.yaml.not-a-mapping"));
        if (root.hasNonNull("doctype") && !base.name().equals(root.get("doctype").asText())) {
            throw new InvalidArgumentException(Message.of("overlay.wrong-doctype", "actual", root.get("doctype").asText(), "expected", base.name()));
        }
        String where = "overlay of " + base.name();
        List<FieldDefinition> fields = new ArrayList<>(base.fields());
        Map<String, FieldTranslation> labels = new LinkedHashMap<>();
        boolean english = Locale.ENGLISH.getLanguage().equals(defaultLocale.getLanguage());
        for (JsonNode m : root.path("fields").path("modify")) {
            String name = m.path("name").asText("");
            int i = indexOf(fields, name);
            if (i < 0) throw new InvalidArgumentException(Message.of("overlay.field.unknown", "field", name, "doctype", base.name()));
            m.fieldNames().forEachRemaining(k -> {
                if (!MODIFIABLE.contains(k)) throw new InvalidArgumentException(Message.of("overlay.property.fixed", "property", k));
            });
            FieldDefinition f = fields.get(i);
            // Stored rows were checked against the DocType the app chose.
            if (f.type() == FieldType.TABLE && (m.has("options") || m.has("default"))) {
                throw new InvalidArgumentException(Message.of("overlay.property.fixed", "property", m.has("options") ? "options" : "default"));
            }
            // The apps' own labels are English: keep them for English readers of a tenant that speaks something else.
            if (m.hasNonNull("label")) labels.put(name, new FieldTranslation(m.get("label").asText(), null));
            fields.set(i, new FieldDefinition(f.name(), f.type(),
                    m.hasNonNull("label") && english ? m.get("label").asText() : f.label(),
                    m.has("required") ? m.get("required").asBoolean() : f.required(),
                    f.readOnly(),
                    m.has("in-list") ? m.get("in-list").asBoolean() : f.inList(),
                    f.projected(),
                    m.has("options") ? DocTypeLoader.options(m) : f.options(),
                    m.has("default") ? DocTypeLoader.defaultValue(f.name(), f.type(), DocTypeLoader.value(m.get("default")), f.defaultValue(), where, wrongDefault)
                            : f.defaultValue(),
                    f.pii(),
                    f.materialised(),
                    f.translatable(),
                    f.currency(),
                    f.currencyField()));
        }
        for (JsonNode a : root.path("fields").path("add")) {
            FieldDefinition f = DocTypeLoader.field(a, where, wrongDefault);
            if (indexOf(fields, f.name()) >= 0) throw new InvalidArgumentException(Message.of("overlay.field.exists", "field", f.name(), "doctype", base.name()));
            if (f.projected() || f.readOnly()) {
                throw new InvalidArgumentException(Message.of("overlay.field.restricted", "field", f.name()));
            }
            // A row's own currency field wins over the document's: adding one would change what stored amounts mean.
            if (base.child() && base.fields().stream().anyMatch(c -> f.name().equals(c.currencyField()))) {
                throw new InvalidArgumentException(Message.of("overlay.field.currency", "field", f.name(), "doctype", base.name()));
            }
            fields.add(f);
        }
        Map<Locale, Translation> translations = new LinkedHashMap<>(base.translations());
        if (!labels.isEmpty()) translations.merge(defaultLocale, new Translation(null, labels), Overlays::over);
        DocTypeLoader.translations(root.path("translations"), fields, where)
                .forEach((locale, t) -> translations.merge(locale, t, Overlays::over));
        return new DocTypeDefinition(base.name(), base.module(), base.kind(), base.submittable(), base.naming(),
                fields, base.permissions(), base.segregationOfDuties(), base.globalTransaction(), base.partitionedByMonth(), translations);
    }

    /** {@code upper} laid over {@code lower}: whatever it leaves out stays as it was, label by label. */
    private static Translation over(Translation lower, Translation upper) {
        Map<String, FieldTranslation> fields = new LinkedHashMap<>(lower.fields());
        upper.fields().forEach((name, t) -> fields.merge(name, t, (below, above) -> {
            Map<String, String> options = new LinkedHashMap<>(below.options());
            options.putAll(above.options());
            return new FieldTranslation(above.label() != null ? above.label() : below.label(), options);
        }));
        return new Translation(upper.label() != null ? upper.label() : lower.label(), fields);
    }

    /** Names of the fields an overlay adds and modifies, for clients that mark them. */
    public static Map<String, List<String>> touchedFields(String yaml) {
        try {
            JsonNode fields = DocTypeLoader.yaml(yaml).path("fields");
            List<String> added = new ArrayList<>();
            List<String> modified = new ArrayList<>();
            fields.path("add").forEach(f -> added.add(f.path("name").asText()));
            fields.path("modify").forEach(f -> modified.add(f.path("name").asText()));
            return Map.of("added", added, "modified", modified);
        } catch (IOException e) {
            return Map.of("added", List.of(), "modified", List.of());
        }
    }

    private static int indexOf(List<FieldDefinition> fields, String name) {
        for (int i = 0; i < fields.size(); i++) if (fields.get(i).name().equals(name)) return i;
        return -1;
    }
}
