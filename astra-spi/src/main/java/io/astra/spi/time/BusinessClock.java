package io.astra.spi.time;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * What day it is for the business: the calendar of the current tenant, in the time zone of its settings. Posting
 * dates, dated document numbers and "how many days ago" come from here, never from the server's own zone or the zone a
 * caller asked to see times in.
 */
public interface BusinessClock {

    /** The tenant's time zone. */
    ZoneId zone();

    Instant instant();

    default ZonedDateTime now() { return instant().atZone(zone()); }

    default LocalDate today() { return dateOf(instant()); }

    /** The tenant's calendar date at {@code instant}. */
    default LocalDate dateOf(Instant instant) { return LocalDate.ofInstant(instant, zone()); }
}
