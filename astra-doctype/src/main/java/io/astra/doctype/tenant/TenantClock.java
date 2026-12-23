package io.astra.doctype.tenant;

import io.astra.spi.tenant.TenantProfile;
import io.astra.spi.time.BusinessClock;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

/** {@link BusinessClock} in the zone of the tenant's settings. */
@ApplicationScoped
public class TenantClock implements BusinessClock {

    @Inject Clock clock;
    @Inject TenantProfile profile;

    @Override public ZoneId zone() { return profile.timeZone(); }

    @Override public Instant instant() { return clock.instant(); }

    /** The machine's clock; a bean, so that a test can stop it at a chosen moment. */
    @Produces
    @DefaultBean
    @ApplicationScoped
    static Clock systemClock() { return Clock.systemUTC(); }
}
