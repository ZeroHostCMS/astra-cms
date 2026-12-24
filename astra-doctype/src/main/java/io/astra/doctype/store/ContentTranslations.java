package io.astra.doctype.store;

import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.i18n.Message;
import io.astra.spi.tenant.TenantProfile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Splits what a caller sends into the document's own values and the translations of its translatable fields.
 * {@code data.<field>} always holds the text in the tenant's default language, so indexes, filters, hooks and
 * replicas keep reading one plain value; the other languages live beside it in {@code data._i18n}, language → field →
 * text, which callers never write directly.
 */
final class ContentTranslations {

    /** Key of a request body that writes several languages at once: {@code { "vi": { "title": … } }}. */
    static final String BODY_KEY = "translations";

    /** Values for {@code data} and, by language tag, texts for {@code data._i18n}. */
    record Input(Map<String, Object> data, Map<String, Map<String, Object>> texts) { }

    private ContentTranslations() { }

    /**
     * @param contentLanguage the request's {@code Content-Language}: the language its translatable fields are in, or
     *                        null for the tenant's default
     */
    static Input split(DocTypeDefinition def, Map<String, Object> input, String contentLanguage, TenantProfile profile) {
        if (input == null) throw DocValidationException.of("doc.body.missing");   // no body, or the JSON value null
        if (input.containsKey(Document.TRANSLATIONS)) {
            throw DocValidationException.of("doctype.field.reserved", "field", Document.TRANSLATIONS);
        }
        if (!def.translatable()) return new Input(new LinkedHashMap<>(input), Map.of());   // a copy: values are normalised in it
        Map<String, Object> data = new LinkedHashMap<>(input);
        Map<String, Map<String, Object>> texts = new LinkedHashMap<>();
        List<Message> errors = new ArrayList<>();
        Locale main = profile.defaultLocale();

        if (contentLanguage != null && !contentLanguage.isBlank()) {
            Optional<Locale> locale = offered(contentLanguage, profile);
            if (locale.isEmpty()) errors.add(notOffered(contentLanguage, profile));
            else if (!locale.get().equals(main)) {
                Map<String, Object> own = new LinkedHashMap<>();
                for (FieldDefinition f : def.fields()) {
                    if (f.translatable() && data.containsKey(f.name())) own.put(f.name(), data.remove(f.name()));
                }
                if (!own.isEmpty()) texts.put(locale.get().toLanguageTag(), own);
            }
        }
        if (def.field(BODY_KEY).isEmpty() && data.containsKey(BODY_KEY)) {
            Object block = data.remove(BODY_KEY);
            if (block instanceof Map<?, ?> languages) {
                languages.forEach((tag, values) -> {
                    Optional<Locale> locale = offered(String.valueOf(tag), profile);
                    if (locale.isEmpty()) {
                        errors.add(notOffered(String.valueOf(tag), profile));
                        return;
                    }
                    if (!(values instanceof Map<?, ?> fields)) {
                        errors.add(Message.of("doc.translation.not-an-object"));
                        return;
                    }
                    Map<String, Object> into = locale.get().equals(main) ? data
                            : texts.computeIfAbsent(locale.get().toLanguageTag(), t -> new LinkedHashMap<>());
                    fields.forEach((name, text) -> into.put(String.valueOf(name), text));
                });
            } else if (block != null) {
                errors.add(Message.of("doc.translation.not-an-object"));
            }
        }
        texts.values().forEach(fields -> fields.forEach((name, text) -> {
            FieldDefinition f = def.field(name).orElse(null);
            if (f == null || !f.translatable()) errors.add(Message.of("doc.translation.field", "field", name, "doctype", def.name()));
            else if (f.readOnly()) errors.add(Message.of("doctype.field.read-only", "field", name));
            else if (text != null && !(text instanceof String)) errors.add(Message.of("doc.translation.not-text", "field", name));
        }));
        if (!errors.isEmpty()) throw DocValidationException.of(errors.stream().distinct().toList());
        return new Input(data, texts);
    }

    /**
     * A document first written in another language: its texts also stand in for the default language's, so required
     * fields, names and indexes have a value until somebody writes that version.
     */
    static void fillDefaults(Input input) {
        input.texts().values().forEach(fields -> fields.forEach((name, text) -> {
            if (input.data().get(name) == null) input.data().put(name, text);
        }));
    }

    /** Merges texts into the document; an empty one removes the translation, so readers get the default again. */
    @SuppressWarnings("unchecked")
    static void merge(Document doc, Map<String, Map<String, Object>> texts) {
        if (texts.isEmpty()) return;
        Map<String, Object> all = new LinkedHashMap<>();
        if (doc.get(Document.TRANSLATIONS) instanceof Map<?, ?> stored) all.putAll((Map<String, Object>) stored);
        texts.forEach((tag, fields) -> {
            Map<String, Object> language = new LinkedHashMap<>();
            if (all.get(tag) instanceof Map<?, ?> stored) language.putAll((Map<String, Object>) stored);
            fields.forEach((name, text) -> {
                if (text == null || text.toString().isBlank()) language.remove(name);
                else language.put(name, text);
            });
            if (language.isEmpty()) all.remove(tag);
            else all.put(tag, language);
        });
        if (all.isEmpty()) doc.data().remove(Document.TRANSLATIONS);
        else doc.set(Document.TRANSLATIONS, all);
    }

    /** Drops every language's text of {@code field}. */
    static void forget(Document doc, String field) {
        if (!(doc.get(Document.TRANSLATIONS) instanceof Map<?, ?> stored)) return;
        Map<String, Map<String, Object>> blank = new LinkedHashMap<>();
        stored.keySet().forEach(tag -> {
            Map<String, Object> none = new LinkedHashMap<>();
            none.put(field, null);
            blank.put(String.valueOf(tag), none);
        });
        merge(doc, blank);
    }

    /** The tenant's language for a tag: the same one, else the same language without the caller's region. */
    private static Optional<Locale> offered(String tag, TenantProfile profile) {
        Locale asked = Locale.forLanguageTag(tag.trim());
        if (asked.getLanguage().isEmpty()) return Optional.empty();
        List<Locale> locales = profile.locales();
        if (locales.contains(asked)) return Optional.of(asked);
        Locale language = Locale.of(asked.getLanguage());
        return locales.contains(language) ? Optional.of(language) : Optional.empty();
    }

    private static Message notOffered(String tag, TenantProfile profile) {
        return Message.of("doc.translation.language", "language", tag.trim(),
                "offered", profile.locales().stream().map(Locale::toLanguageTag).toList());
    }
}
