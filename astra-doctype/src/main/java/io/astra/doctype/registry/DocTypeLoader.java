package io.astra.doctype.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.astra.doctype.store.TypedValues;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.DocTypeDefinition.FieldTranslation;
import io.astra.spi.doctype.DocTypeDefinition.Translation;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.doctype.PermissionRule;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** Parses a DocType YAML resource into an immutable {@link DocTypeDefinition}. */
final class DocTypeLoader {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private DocTypeLoader() { }

    static DocTypeDefinition load(ClassLoader cl, String resource) {
        try (InputStream in = cl.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("DocType resource not found: " + resource);
            return fromNode(YAML.readTree(in), resource);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read DocType " + resource, e);
        }
    }

    /** One field declaration of an app's DocType, where a wrong default is an error. */
    private static FieldDefinition field(JsonNode f, String where) {
        return field(f, where, e -> { throw e; });
    }

    /**
     * One field declaration, as written in a DocType or an overlay.
     *
     * @param wrongDefault told of a default that the field itself would refuse; when it returns, the field has none
     */
    static FieldDefinition field(JsonNode f, String where, Consumer<InvalidArgumentException> wrongDefault) {
        String fieldName = f.path("name").asText("");
        if (!fieldName.matches("[a-z][a-z0-9_]{0,50}")) {
            throw new InvalidArgumentException(Message.of("doctype.field.name-invalid", "where", where, "field", fieldName));
        }
        JsonNode projected = f.path("projected");
        boolean materialised = projected.isTextual() && "materialised".equals(projected.asText());
        if (projected.isTextual() && !materialised) {
            throw new InvalidArgumentException(Message.of("doctype.field.projected-invalid", "where", where, "field", fieldName));
        }
        String typeName = f.path("type").asText("Data");
        FieldType type = Arrays.stream(FieldType.values()).filter(t -> t.name().replace("_", "").equals(typeName.toUpperCase(Locale.ROOT))).findFirst()
                .orElseThrow(() -> new InvalidArgumentException(Message.of("doctype.field.type-invalid",
                        "where", where, "field", fieldName, "type", typeName)));
        Object defaultValue = f.hasNonNull("default")
                ? defaultValue(fieldName, type, YAML.convertValue(f.get("default"), Object.class), null, where, wrongDefault) : null;
        try {
            return new FieldDefinition(
                    fieldName,
                    type,
                    f.path("label").asText(null),
                    f.path("required").asBoolean(false),
                    f.path("read-only").asBoolean(false),
                    f.path("in-list").asBoolean(false),
                    materialised || projected.asBoolean(false),
                    options(f),
                    defaultValue,
                    f.path("pii").asBoolean(false),
                    materialised,
                    f.path("translatable").asBoolean(false),
                    f.path("currency").asText(null),
                    f.path("currency-field").asText(null));
        } catch (IllegalArgumentException e) {
            throw new InvalidArgumentException(Message.of("doctype.field.definition-invalid", "where", where, "cause", Message.of(e)), e);
        }
    }

    /** {@code value} when the field accepts it, else {@code fallback}, after telling {@code wrongDefault}. */
    static Object defaultValue(String field, FieldType type, Object value, Object fallback, String where, Consumer<InvalidArgumentException> wrongDefault) {
        try {
            TypedValues.requireDefault(field, type, value);
            return value;
        } catch (InvalidArgumentException e) {
            wrongDefault.accept(new InvalidArgumentException(Message.of("doctype.field.definition-invalid", "where", where, "cause", Message.of(e)), e));
            return fallback;
        }
    }

    static List<String> options(JsonNode f) {
        List<String> options = new ArrayList<>();
        if (f.path("options").isArray()) f.path("options").forEach(o -> options.add(o.asText()));
        else if (f.hasNonNull("options")) options.add(f.get("options").asText());
        return options;
    }

    /**
     * The {@code translations} block of a DocType or an overlay: language → its label and its fields' labels, a field
     * being a plain label or {@code { label: …, options: { value: label } }}. What it names must exist in {@code fields}.
     */
    static Map<Locale, Translation> translations(JsonNode block, List<FieldDefinition> fields, String where) {
        Map<Locale, Translation> out = new LinkedHashMap<>();
        block.properties().forEach(language -> {
            Locale locale = Locale.forLanguageTag(language.getKey());
            if (locale.getLanguage().isEmpty()) {
                throw new InvalidArgumentException(Message.of("doctype.translation.locale-invalid", "where", where, "locale", language.getKey()));
            }
            Map<String, FieldTranslation> translated = new LinkedHashMap<>();
            language.getValue().path("fields").properties().forEach(f -> {
                FieldDefinition field = fields.stream().filter(d -> d.name().equals(f.getKey())).findFirst()
                        .orElseThrow(() -> new InvalidArgumentException(Message.of("doctype.translation.field-unknown",
                                "where", where, "locale", language.getKey(), "field", f.getKey())));
                Map<String, String> options = new LinkedHashMap<>();
                f.getValue().path("options").properties().forEach(o -> {
                    if (field.type() != FieldType.SELECT || !field.options().contains(o.getKey())) {
                        throw new InvalidArgumentException(Message.of("doctype.translation.option-unknown",
                                "where", where, "locale", language.getKey(), "field", field.name(), "option", o.getKey()));
                    }
                    options.put(o.getKey(), o.getValue().asText());
                });
                String label = f.getValue().isValueNode() ? f.getValue().asText(null) : f.getValue().path("label").asText(null);
                translated.put(field.name(), new FieldTranslation(label, options));
            });
            out.put(locale, new Translation(language.getValue().path("label").asText(null), translated));
        });
        return out;
    }

    static Object value(JsonNode node) {
        return YAML.convertValue(node, Object.class);
    }

    static JsonNode yaml(String text) throws IOException {
        return YAML.readTree(text);
    }

    private static DocTypeDefinition fromNode(JsonNode root, String resource) {
        List<FieldDefinition> fields = new ArrayList<>();
        for (JsonNode f : root.path("fields")) fields.add(field(f, "DocType " + resource));
        List<PermissionRule> permissions = new ArrayList<>();
        for (JsonNode p : root.path("permissions")) {
            JsonNode read = p.path("read");
            boolean readOwn = read.isTextual() && "own".equals(read.asText());
            boolean readByTools = read.isTextual() && "tools".equals(read.asText());
            if (!read.isMissingNode() && !read.isBoolean() && !readOwn && !readByTools) {
                throw new InvalidArgumentException(Message.of("doctype.permission.read-invalid",
                        "where", "DocType " + resource, "role", p.path("role").asText(""), "value", read.toString()));
            }
            permissions.add(new PermissionRule(
                    p.path("role").asText(null),
                    read.asBoolean(false),
                    p.path("create").asBoolean(false),
                    p.path("write").asBoolean(false),
                    p.path("if-owner").asBoolean(false),
                    p.path("submit").asBoolean(false),
                    p.path("cancel").asBoolean(false),
                    readOwn,
                    readByTools));
        }
        JsonNode naming = root.path("naming");
        String partition = root.path("partition").asText("none");
        if (!partition.equals("none") && !partition.equals("month")) {
            throw new IllegalStateException("DocType " + resource + ": partition must be month or none, not " + partition);
        }
        try {
            return new DocTypeDefinition(
                    root.path("name").asText(null),
                    root.path("module").asText("core"),
                    root.path("kind").asText(null),
                    root.path("submittable").asBoolean(false),
                    naming.isMissingNode() ? DocTypeDefinition.Naming.AUTO
                            : new DocTypeDefinition.Naming(naming.path("field").asText(null), naming.path("series").asText(null),
                                    naming.path("gapless").asBoolean(true)),
                    fields,
                    permissions,
                    root.path("segregation-of-duties").asBoolean(false),
                    "global".equals(root.path("transaction").asText("local")),
                    partition.equals("month"),
                    translations(root.path("translations"), fields, "DocType " + resource));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(resource + ": " + e.getMessage());
        }
    }
}
