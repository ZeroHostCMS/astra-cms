package io.astra.doctype.tenant;

import io.astra.doctype.store.DocumentStore;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.Document;
import io.astra.spi.i18n.Catalog;
import io.astra.spi.tenant.TenantContext;
import io.astra.spi.tenant.TenantProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.Collection;
import java.util.Currency;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link TenantProfile} from the tenant's {@code TenantSettings} document, read under row-level security like any
 * other. Cached per tenant the way DocType overlays are: the pod that saves a change drops its copy at once, other
 * pods pick it up within {@link #TTL_MILLIS}.
 */
@ApplicationScoped
public class TenantSettingsService implements TenantProfile {

    public static final String DOCTYPE = "TenantSettings";
    public static final String NAME = "settings";
    static final long TTL_MILLIS = 2_000;

    record Settings(Locale defaultLocale, List<Locale> locales, ZoneId timeZone, Currency baseCurrency) { }

    private record Cached(Settings settings, long loadedAt) { }

    @Inject DocumentStore store;
    @Inject TenantTransactions tx;

    @ConfigProperty(name = "astra.tenancy.default-time-zone", defaultValue = "UTC")
    ZoneId defaultTimeZone;

    @ConfigProperty(name = "astra.tenancy.default-currency", defaultValue = "VND")
    String defaultCurrency;

    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    @Override public Locale defaultLocale() { return settings().defaultLocale(); }
    @Override public List<Locale> locales() { return settings().locales(); }
    @Override public ZoneId timeZone() { return settings().timeZone(); }
    @Override public Currency baseCurrency() { return settings().baseCurrency(); }

    private Settings settings() {
        String tenant = TenantContext.require();
        Cached c = cache.get(tenant);
        if (c != null && System.currentTimeMillis() - c.loadedAt() < TTL_MILLIS) return c.settings();
        Settings s = of(store.get(DOCTYPE, NAME).map(Document::data).orElse(Map.of()));
        // Inside an open transaction the document may be a change that is still rolled back: use it, do not share it.
        if (!TenantTransactions.open()) cache.put(tenant, new Cached(s, System.currentTimeMillis()));
        return s;
    }

    /**
     * The base currency for a posting, which must not change until that posting commits: read past the cache, under a
     * lock that {@link #lockForChange} waits for. Postings do not wait for each other.
     */
    public Currency lockBaseCurrency(Connection conn) throws SQLException {
        lock(conn, "pg_advisory_xact_lock_shared");
        return of(store.get(DOCTYPE, NAME).map(Document::data).orElse(Map.of())).baseCurrency();
    }

    /**
     * The settings in force, read past every instance's cache, for a change that must not be compared with a stale copy.
     * Keeps postings and other changes out until this transaction ends; those already open have committed when it returns.
     */
    public Settings lockForChange() {
        return tx.inTenantTx(conn -> {
            lock(conn, "pg_advisory_xact_lock");
            return of(store.get(DOCTYPE, NAME).map(Document::data).orElse(Map.of()));
        });
    }

    private static void lock(Connection conn, String function) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT " + function + "(hashtextextended('astra_base_currency/' || ?, 0))")) {
            ps.setString(1, TenantContext.require());
            ps.execute();
        }
    }

    void forget() {
        cache.remove(TenantContext.require());
    }

    /** The settings a document stands for, defaults filled in; its values were validated when it was saved. */
    Settings of(Map<String, Object> data) {
        Locale locale = text(data, "default_locale") == null ? Locale.ENGLISH : Locale.forLanguageTag(text(data, "default_locale"));
        Set<Locale> locales = new LinkedHashSet<>(List.of(locale));
        if (data.get("locales") instanceof Collection<?> tags) tags.forEach(t -> locales.add(Locale.forLanguageTag(t.toString())));
        else locales.addAll(Catalog.SYSTEM_LOCALES);
        return new Settings(locale, List.copyOf(locales),
                text(data, "time_zone") == null ? defaultTimeZone : ZoneId.of(text(data, "time_zone")),
                Currency.getInstance(text(data, "base_currency") == null ? defaultCurrency : text(data, "base_currency")));
    }

    static String text(Map<String, Object> data, String field) {
        Object v = data.get(field);
        return v == null || v.toString().isBlank() ? null : v.toString().trim();
    }
}
