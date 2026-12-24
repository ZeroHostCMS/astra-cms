package io.astra.doctype.tenant;

import io.astra.doctype.store.DocTables;
import io.astra.doctype.store.TenantTransactions;
import io.astra.spi.doc.DocValidationException;
import io.astra.spi.doc.Document;
import io.astra.spi.hook.DocLifecycleHook;
import io.astra.spi.i18n.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Currency;
import java.util.IllformedLocaleException;
import java.util.List;
import java.util.Locale;

/**
 * Keeps {@code TenantSettings} usable: every value must be one the JDK knows, and the two settings that stored data
 * depends on cannot change under it. Ledger amounts are in the base currency, and {@code data.<field>} of a translated
 * document is in the default language; changing either would silently change what existing rows mean.
 */
@ApplicationScoped
public class TenantSettingsHook implements DocLifecycleHook {

    @Inject TenantSettingsService settings;
    @Inject TenantTransactions tx;

    @Override
    public String doctype() { return TenantSettingsService.DOCTYPE; }

    @Override
    public void beforeSave(Document doc) {
        List<Message> errors = new ArrayList<>();
        String locale = TenantSettingsService.text(doc.data(), "default_locale");
        if (locale != null && !isLocale(locale)) errors.add(Message.of("tenant.locale.invalid", "field", "default_locale", "value", locale));
        Object locales = doc.get("locales");
        if (locales instanceof Collection<?> tags && !tags.isEmpty()) {
            for (Object tag : tags) {
                if (!isLocale(String.valueOf(tag))) errors.add(Message.of("tenant.locale.invalid", "field", "locales", "value", String.valueOf(tag)));
            }
        } else if (locales != null) {
            errors.add(Message.of("tenant.locales.not-a-list", "field", "locales"));
        }
        String zone = TenantSettingsService.text(doc.data(), "time_zone");
        if (zone != null && !isZone(zone)) errors.add(Message.of("tenant.timezone.invalid", "field", "time_zone", "value", zone));
        String currency = TenantSettingsService.text(doc.data(), "base_currency");
        if (currency != null && !isCurrency(currency)) errors.add(Message.of("money.currency.unknown", "field", "base_currency", "value", currency));
        if (!errors.isEmpty()) throw DocValidationException.of(errors);

        TenantSettingsService.Settings next = settings.of(doc.data());
        TenantSettingsService.Settings current = settings.lockForChange();
        if (locales != null && ((Collection<?>) locales).stream().noneMatch(t -> Locale.forLanguageTag(t.toString()).equals(next.defaultLocale()))) {
            errors.add(Message.of("tenant.locale.default-not-offered", "field", "locales", "value", next.defaultLocale().toLanguageTag()));
        }
        if (!next.baseCurrency().equals(current.baseCurrency()) && ledgerInUse()) {
            errors.add(Message.of("tenant.currency.in-use", "field", "base_currency", "current", current.baseCurrency().getCurrencyCode()));
        }
        if (!next.defaultLocale().equals(current.defaultLocale()) && translatedDocuments()) {
            errors.add(Message.of("tenant.locale.in-use", "field", "default_locale", "current", current.defaultLocale().toLanguageTag()));
        }
        if (!errors.isEmpty()) throw DocValidationException.of(errors);
    }

    @Override
    public void afterSave(Document doc) {
        settings.forget();
    }

    /** Postings are held off by {@link TenantSettingsService#lockForChange}, so none can slip in between this check and the change. */
    private boolean ledgerInUse() {
        return exists("SELECT 1 FROM astra_ledger") || exists("SELECT 1 FROM astra_stock_ledger");
    }

    private boolean translatedDocuments() {
        return DocTables.all().stream().anyMatch(table -> exists("SELECT 1 FROM " + table + " WHERE jsonb_exists(data, '" + Document.TRANSLATIONS + "')"));
    }

    /** Whether the query finds a row of this tenant (row-level security hides the others'). */
    private boolean exists(String query) {
        return tx.inTenantTx(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT EXISTS (" + query + ")"); ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        });
    }

    private static boolean isLocale(String tag) {
        try {
            return !new Locale.Builder().setLanguageTag(tag).build().getLanguage().isEmpty();
        } catch (IllformedLocaleException e) {
            return false;
        }
    }

    private static boolean isZone(String zone) {
        try {
            ZoneId.of(zone);
            return true;
        } catch (DateTimeException e) {
            return false;
        }
    }

    private static boolean isCurrency(String code) {
        try {
            return Currency.getInstance(code).getDefaultFractionDigits() >= 0;   // XXX, XAU… are codes, not money
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
