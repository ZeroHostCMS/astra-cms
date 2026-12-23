package io.astra.spi.app;

import io.astra.spi.i18n.Messages;
import io.astra.spi.i18n.RequestLocale;
import io.astra.spi.integration.PartnerHttp;

import java.util.Locale;
import java.util.Map;

/**
 * What a Tier 1 plugin receives when it starts. Deliberately small: no document access, no ledger, no kernel types,
 * so an isolated-JVM plugin cannot write the books; it can only answer the call it was loaded for.
 */
public interface PluginContext {

    /** {@code id@version} of this plugin. */
    String identity();

    /** HTTP limited to the hosts the manifest grants. */
    PartnerHttp http();

    /** Plugin settings from the manifest's {@code config} block. */
    Map<String, String> config();

    /**
     * The plugin's own sentences, from {@code META-INF/astra/i18n/messages.properties} and {@code messages_vi.properties}
     * in its jar, in the language of the call. Every code starts with the plugin's id and a dot. An exception that
     * carries a {@link io.astra.spi.i18n.Message} is translated the same way before it reaches the caller.
     */
    Messages messages();

    /** The language of the call being answered; English outside one. */
    default Locale locale() { return RequestLocale.locale(); }

    System.Logger log();
}
