package io.astra.doctype.registry;

import io.astra.kernel.app.AppRegistry;
import io.astra.spi.doctype.DocTypeDefinition;
import io.astra.spi.doctype.FieldDefinition;
import io.astra.spi.doctype.FieldType;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.LocalizedException;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Global (tenant-independent) DocType metadata, loaded once from every installed app.
 * Per-tenant overlays will layer on top of this registry in a later phase.
 */
@ApplicationScoped
public class DocTypeRegistry {

    private static final Logger LOG = Logger.getLogger(DocTypeRegistry.class);

    private final Map<String, DocTypeDefinition> doctypes = new LinkedHashMap<>();
    private final Map<String, String> owners = new LinkedHashMap<>();

    @Inject
    public DocTypeRegistry(AppRegistry apps) {
        apps.apps().forEach(app -> app.doctypeResources().forEach(res -> {
            DocTypeDefinition def = DocTypeLoader.load(app.getClass().getClassLoader(), res);
            DocTypeDefinition previous = doctypes.putIfAbsent(def.name(), def);
            if (previous != null) {
                throw new IllegalStateException("DocType " + def.name() + " declared twice (" + app.id() + ")");
            }
            owners.put(def.name(), app.id());
            LOG.infof("DocType %s registered by %s (%d fields)", def.name(), app.id(), def.fields().size());
        }));
        doctypes.values().forEach(def -> checkRelations(def, doctypes::get));   // an app may use another app's DocTypes: only when all are known
    }

    /**
     * Checks what one definition alone cannot tell: a Table holds rows of a child DocType, a Link leads to one that has
     * documents, and a row's currency field exists in the row or in every document that holds such rows.
     *
     * @param def   a registered DocType, or one with a tenant's overlay applied
     * @param known the other DocTypes by name, null for an unknown one: as registered, or as the tenant has them
     */
    void checkRelations(DocTypeDefinition def, Function<String, DocTypeDefinition> known) {
        for (FieldDefinition f : def.fields()) {
            if (f.options().isEmpty()) continue;
            DocTypeDefinition target = known.apply(f.options().getFirst());
            if (f.type() == FieldType.TABLE) {
                if (target == null || !target.child()) {
                    throw new InvalidArgumentException(Message.of("doctype.table.not-a-child", "field", f.name(), "doctype", def.name(), "target", f.options().getFirst()));
                }
                checkRowCurrencies(def, f, target);
            } else if (f.type() == FieldType.LINK && target != null && target.child()) {
                throw new InvalidArgumentException(Message.of("doctype.link.child", "field", f.name(), "doctype", def.name(), "target", target.name()));
            }
        }
        if (!def.child()) return;
        for (String name : doctypes.keySet()) {
            DocTypeDefinition parent = known.apply(name);
            for (FieldDefinition table : parent.tables()) {
                if (table.options().getFirst().equals(def.name())) checkRowCurrencies(parent, table, def);
            }
        }
    }

    private static void checkRowCurrencies(DocTypeDefinition parent, FieldDefinition table, DocTypeDefinition child) {
        for (FieldDefinition f : child.fields()) {
            if (f.currencyField() == null || child.field(f.currencyField()).isPresent()) continue;
            if (parent.field(f.currencyField()).filter(c -> c.type() == FieldType.CURRENCY_CODE).isEmpty()) {
                throw new InvalidArgumentException(Message.of("doctype.table.currency-field", "field", table.name() + "." + f.name(),
                        "currency_field", f.currencyField(), "child", child.name(), "doctype", parent.name()));
            }
        }
    }

    public Optional<DocTypeDefinition> find(String name) { return Optional.ofNullable(doctypes.get(name)); }

    public DocTypeDefinition require(String name) {
        return find(name).orElseThrow(() -> new DocTypeNotFoundException(name));
    }

    public Collection<DocTypeDefinition> all() { return doctypes.values(); }

    /** Names of the DocTypes contributed by one app, in registration order. */
    public List<String> namesByApp(String appId) {
        return owners.entrySet().stream().filter(e -> e.getValue().equals(appId)).map(Map.Entry::getKey).toList();
    }

    public static class DocTypeNotFoundException extends LocalizedException {
        public DocTypeNotFoundException(String name) { super(404, Message.of("doctype.unknown", "doctype", name)); }
    }
}
