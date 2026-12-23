package io.astra.spi.i18n;

import java.time.ZoneId;
import java.util.Locale;
import java.util.Optional;

/**
 * The language negotiated for the current request and the time zone the caller wants date-times shown in, carried in a
 * {@link ScopedValue} next to {@link io.astra.spi.tenant.TenantContext}. Background jobs run in their tenant's default
 * language and without a display zone. The display zone never decides a business date: that is
 * {@link io.astra.spi.time.BusinessClock}, in the tenant's own zone.
 */
public final class RequestLocale {

    private record Bound(Locale locale, ZoneId displayZone) { }

    private static final ScopedValue<Bound> CURRENT = ScopedValue.newInstance();

    private RequestLocale() { }

    public static <T, X extends Throwable> T call(Locale locale, ZoneId displayZone, ScopedValue.CallableOp<T, X> task) throws X {
        return ScopedValue.where(CURRENT, new Bound(locale, displayZone)).call(task);
    }

    public static void run(Locale locale, ZoneId displayZone, Runnable task) {
        ScopedValue.where(CURRENT, new Bound(locale, displayZone)).run(task);
    }

    /** The bound language, or empty where nothing negotiated one (startup, a fixture). */
    public static Optional<Locale> current() {
        return CURRENT.isBound() ? Optional.ofNullable(CURRENT.get().locale()) : Optional.empty();
    }

    /** The bound language, English when none is bound. */
    public static Locale locale() {
        return current().orElse(Locale.ENGLISH);
    }

    /** The zone of {@code X-Astra-Timezone}, when the caller sent one. */
    public static Optional<ZoneId> displayZone() {
        return CURRENT.isBound() ? Optional.ofNullable(CURRENT.get().displayZone()) : Optional.empty();
    }
}
