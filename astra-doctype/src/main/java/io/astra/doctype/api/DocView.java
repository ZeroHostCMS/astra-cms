package io.astra.doctype.api;

import io.astra.doctype.registry.DocTypeOverlays;
import io.astra.doctype.store.Datetimes;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.i18n.RequestLocale;
import io.astra.spi.tenant.TenantProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * What a reader sees of a document's {@code data}: translatable fields in the reader's language where a translation
 * exists, a currency code where an older document has none,
 * and date-times in the zone the reader asked for. The stored translations themselves stay inside.
 */
@ApplicationScoped
public class DocView {

    @Inject DocTypeOverlays doctypes;
    @Inject TenantProfile profile;

    /** The document's fields in the language of the current request. */
    public Map<String, Object> data(Document d) {
        DocTypeDefinition def = doctypes.effective(d.doctype());
        Locale locale = RequestLocale.locale();
        Optional<ZoneId> zone = RequestLocale.displayZone();
        boolean translate = !locale.equals(profile.defaultLocale());
        Map<String, Object> data = shown(def, d.data(), zone);
        data.remove(Document.TRANSLATIONS);
        for (FieldDefinition f : def.fields()) {
            if (f.translatable() && translate) d.translation(locale, f.name()).ifPresent(text -> data.put(f.name(), text));
            if (f.type() == FieldType.TABLE && data.get(f.name()) != null) {
                DocTypeDefinition child = doctypes.effective(f.options().getFirst());
                data.put(f.name(), d.rows(f.name()).stream().map(row -> shown(child, row.data(), zone)).toList());
            }
        }
        return data;
    }

    /** A copy of a document's or a row's fields with date-times and currency codes as a reader sees them. */
    private Map<String, Object> shown(DocTypeDefinition def, Map<String, Object> stored, Optional<ZoneId> zone) {
        Map<String, Object> data = new LinkedHashMap<>(stored);
        for (FieldDefinition f : def.fields()) {
            if (f.type() == FieldType.DATETIME && data.get(f.name()) != null) {
                // Always with an offset, so that a client may write back what it read.
                if (zone.isEmpty()) data.put(f.name(), Datetimes.explicit(data.get(f.name())));
                else Datetimes.shown(data.get(f.name()), zone.get()).ifPresent(text -> data.put(f.name(), text));
            }
            if (f.type() == FieldType.CURRENCY_CODE && data.get(f.name()) == null) {
                data.put(f.name(), profile.baseCurrency().getCurrencyCode());
            }
        }
        return data;
    }

    /** A kernel timestamp as the caller asked to see it: in the zone of {@code X-Astra-Timezone}, else as it is, in UTC. */
    public static Object time(Instant t) {
        if (t == null) return null;
        return RequestLocale.displayZone().<Object>map(zone -> DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(t.atZone(zone))).orElse(t);
    }

    /** Every language's texts, language → field → text, the default language included; for an editor. */
    public Map<String, Object> translations(Document d) {
        DocTypeDefinition def = doctypes.effective(d.doctype());
        Map<String, Object> out = new LinkedHashMap<>();
        for (Locale locale : profile.locales()) {
            Map<String, Object> texts = new LinkedHashMap<>();
            for (FieldDefinition f : def.fields()) {
                if (!f.translatable()) continue;
                if (locale.equals(profile.defaultLocale())) {
                    if (d.get(f.name()) != null) texts.put(f.name(), d.get(f.name()));
                } else {
                    stored(d, locale, f.name(), texts);
                }
            }
            if (!texts.isEmpty()) out.put(locale.toLanguageTag(), texts);
        }
        return out;
    }

    private static void stored(Document d, Locale locale, String field, Map<String, Object> into) {
        if (d.get(Document.TRANSLATIONS) instanceof Map<?, ?> all && all.get(locale.toLanguageTag()) instanceof Map<?, ?> texts
                && texts.get(field) != null) {
            into.put(field, texts.get(field));
        }
    }
}
