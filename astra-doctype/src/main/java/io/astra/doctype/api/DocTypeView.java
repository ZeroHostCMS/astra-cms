package io.astra.doctype.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.tenant.TenantProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A DocType as the metadata API shows it: everything it declares, with labels in the reader's language.
 * {@code options} stays the list of stored values; what people read for them is in {@code optionLabels}.
 */
@ApplicationScoped
public class DocTypeView {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };

    @Inject ObjectMapper json;
    @Inject TenantProfile profile;

    /** @param allTranslations also list every translation, for an editor of overlays */
    @SuppressWarnings("unchecked")
    public Map<String, Object> of(DocTypeDefinition def, Locale locale, boolean allTranslations) {
        Map<String, Object> view = json.convertValue(def, MAP);
        view.put("label", def.label(locale));
        List<Map<String, Object>> fields = new ArrayList<>();
        for (Object o : (List<Object>) view.get("fields")) {
            Map<String, Object> f = (Map<String, Object>) o;
            FieldDefinition field = def.field(f.get("name").toString()).orElseThrow();
            f.put("label", def.fieldLabel(field.name(), locale));
            if (field.type() == FieldType.SELECT) {
                Map<String, String> labels = new LinkedHashMap<>();
                field.options().forEach(v -> labels.put(v, def.optionLabel(field.name(), v, locale)));
                f.put("optionLabels", labels);
            }
            if (field.type() == FieldType.CURRENCY) {
                // What the amount is in unless currencyField says otherwise in the document.
                Currency currency = field.currency() != null ? Currency.getInstance(field.currency()) : profile.baseCurrency();
                f.put("defaultCurrency", currency.getCurrencyCode());
                if (field.currencyField() == null) f.put("fractionDigits", currency.getDefaultFractionDigits());
            }
            fields.add(f);
        }
        view.put("fields", fields);
        if (allTranslations) {
            Map<String, Object> translations = new LinkedHashMap<>();
            def.translations().forEach((l, t) -> translations.put(l.toLanguageTag(), t));
            view.put("translations", translations);
        } else {
            view.remove("translations");
        }
        return view;
    }
}
