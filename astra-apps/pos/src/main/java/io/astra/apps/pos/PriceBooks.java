package io.astra.apps.pos;

import java.util.Optional;

/** The price books of the current tenant. */
public interface PriceBooks {

    /** The book a till used, or empty when the tenant never had it. */
    Optional<PriceBook> version(String version);
}
