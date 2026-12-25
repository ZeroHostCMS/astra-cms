package io.astra.spi.release;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Declares an extension slot that releases can fill, and vets an artifact before it can be approved. The app that
 * calls the slot contributes its contract (for example {@code carrier.booking}, Tier 1, {@code CarrierAdapter}).
 */
public interface SlotContract {

    /** Slot name, for example {@code carrier.booking}. */
    String slot();

    /** {@code isolated-jvm}, {@code wasm} or {@code rules}. */
    String tier();

    /** For {@code isolated-jvm} slots: the SPI interface the plugin's entrypoint must implement. */
    default Class<?> spi() { return null; }

    /**
     * Runs the artifact once on sample input. Throw {@link io.astra.spi.doc.DocValidationException} to refuse it;
     * return a one-line summary for the release's {@code self_test} field.
     */
    default String selfTest(byte[] artifact) { return "loaded"; }

    /**
     * For {@code isolated-jvm} slots: tries the plugin on samples while an admin approves the release, before it can
     * serve anybody. A draft is never tried, because trying a jar runs it. Throw
     * {@link io.astra.spi.doc.DocValidationException} to refuse the approval; a call of the plugin that fails refuses it
     * too.
     *
     * @param copies gives the plugin as {@link #spi}, each time loaded anew: a copy shares nothing in memory with the ones
     *               before it, like the plugin on another pod
     * @return a one-line summary for the release's {@code self_test} field; empty when the slot tries nothing
     */
    default Optional<String> trial(Supplier<Object> copies) { return Optional.empty(); }
}
