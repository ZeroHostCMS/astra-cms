package io.astra.spi.tenant;

import java.time.ZoneId;
import java.util.Currency;
import java.util.List;
import java.util.Locale;

/**
 * How the tenant in scope works: its languages, the time zone that decides its business dates and the currency its
 * books are kept in. Read from the tenant's {@code TenantSettings} document; what it leaves out comes from the
 * platform's defaults. Injected by apps; every call answers for {@link TenantContext}'s current tenant.
 */
public interface TenantProfile {

    /** The language of untranslated content and of callers who ask for none the tenant offers. */
    Locale defaultLocale();

    /** The languages the tenant offers, the default one included. */
    List<Locale> locales();

    ZoneId timeZone();

    Currency baseCurrency();
}
