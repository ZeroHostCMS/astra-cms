package io.astra.pluginhost.jvm;

import io.astra.spi.i18n.Message;
import io.astra.spi.i18n.Translations;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;

/**
 * One call of a plugin: for whom it is made, what the plugin was given for that tenant, and how to keep that out of
 * whatever leaves the call as text. The tenant is the one that was bound when the platform made the call. A plugin can
 * bind another one with the SPI, but it cannot reach this class, so that changes nothing about what it is given.
 */
final class PluginCall {

    static final ScopedValue<PluginCall> CURRENT = ScopedValue.newInstance();

    private static final String HIDDEN = "***";
    /** Something shorter guards nothing, and to blank it out would make sentences unreadable. */
    private static final int SHORTEST_SECRET = 6;

    private final PluginManifest manifest;
    private final String tenant;
    private final PartnerSettings source;
    private final long until;
    private Map<String, String> settings;

    /** @param tenant null when no tenant is bound */
    PluginCall(PluginManifest manifest, String tenant, PartnerSettings source) {
        this.manifest = manifest;
        this.tenant = tenant;
        this.source = source;
        this.until = System.nanoTime() + manifest.timeout().toNanos();
    }

    /** Until the platform gives the call up. */
    Duration left() { return Duration.ofNanos(until - System.nanoTime()); }

    /** The same ones for the whole call, also when somebody changes them meanwhile. */
    synchronized Map<String, String> settings() {
        if (settings == null) settings = tenant == null ? Map.of() : source.of(tenant, manifest.id());
        return settings;
    }

    /** The values to keep out of texts, longest first. A setting that the plugin's own manifest has a default for is not one. */
    private synchronized List<String> secrets() {
        if (settings == null) return List.of();   // the plugin has not seen any
        return settings.entrySet().stream().filter(e -> !manifest.config().containsKey(e.getKey())).map(Map.Entry::getValue)
                .filter(v -> v.length() >= SHORTEST_SECRET).sorted(Comparator.comparingInt(String::length).reversed()).toList();
    }

    String clean(String text) {
        if (text == null) return null;
        for (String secret : secrets()) text = text.replace(secret, HIDDEN);
        return text;
    }

    Message clean(Message message) {
        if (secrets().isEmpty()) return message;
        Map<String, Object> params = new LinkedHashMap<>();
        message.params().forEach((name, value) -> params.put(name, clean(value)));
        return new Message(message.code(), params);
    }

    private Object clean(Object value) {
        if (value instanceof Translations t) {
            Map<Locale, String> texts = new LinkedHashMap<>();
            t.texts().forEach((locale, text) -> texts.put(locale, clean(text)));
            return new Translations(texts);
        }
        if (value instanceof Message m) return clean(m);
        String text = String.valueOf(value);
        String cleaned = clean(text);
        return cleaned.equals(text) ? value : cleaned;
    }

    /** The exception itself, unless it or one it was caused by says a secret; then one that stands in for it. */
    Throwable clean(Throwable thrown) {
        if (thrown == null || secrets().isEmpty()) return thrown;
        StringWriter all = new StringWriter();
        thrown.printStackTrace(new PrintWriter(all));
        String text = all.toString();
        if (clean(text).equals(text)) return thrown;
        Throwable instead = new IllegalStateException(clean(thrown.toString()));
        instead.setStackTrace(thrown.getStackTrace());
        return instead;
    }

    /** The log of a plugin, without the secrets of the call that writes. */
    record Log(System.Logger to) implements System.Logger {
        @Override public String getName() { return to.getName(); }
        @Override public boolean isLoggable(Level level) { return to.isLoggable(level); }

        @Override
        public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
            if (!CURRENT.isBound()) to.log(level, bundle, msg, thrown);
            else to.log(level, bundle, CURRENT.get().clean(msg), CURRENT.get().clean(thrown));
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String format, Object... params) {
            if (!CURRENT.isBound() || params == null) {
                to.log(level, bundle, CURRENT.isBound() ? CURRENT.get().clean(format) : format, params);
                return;
            }
            Object[] cleaned = new Object[params.length];
            for (int i = 0; i < params.length; i++) cleaned[i] = params[i] == null ? null : CURRENT.get().clean(params[i]);
            to.log(level, bundle, CURRENT.get().clean(format), cleaned);
        }
    }
}
