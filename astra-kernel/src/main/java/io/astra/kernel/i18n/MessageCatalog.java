package io.astra.kernel.i18n;

import io.astra.kernel.tenant.TenantRequest;
import io.astra.spi.i18n.Catalog;
import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Messages;
import io.astra.spi.i18n.RequestLocale;
import io.quarkus.arc.Arc;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.jboss.logging.Logger;

import java.util.Locale;

/**
 * The messages of every module and app in this image. Read at startup, so a code declared twice stops the server
 * instead of surfacing as a wrong sentence later.
 */
@ApplicationScoped
public class MessageCatalog implements Messages {

    private static final Logger LOG = Logger.getLogger(MessageCatalog.class);

    void onStart(@Observes @Priority(1) StartupEvent ev) {
        Catalog catalog = Catalog.install(Thread.currentThread().getContextClassLoader());
        for (Locale l : Catalog.SYSTEM_LOCALES) LOG.infof("Messages in %s: %d", l.toLanguageTag(), catalog.codes(l).size());
    }

    @Override
    public String text(Message message) {
        return text(message, locale());
    }

    @Override
    public String text(Message message, Locale locale) {
        return Catalog.installed().format(message, locale);
    }

    /** The caller's language: from the scope, or from the request where the scope has already ended (exception mappers). */
    private static Locale locale() {
        return RequestLocale.current().orElseGet(() -> {
            TenantRequest request = Arc.container().requestContext().isActive() ? Arc.container().instance(TenantRequest.class).get() : null;
            return request != null && request.locale() != null ? request.locale() : Locale.ENGLISH;
        });
    }
}
