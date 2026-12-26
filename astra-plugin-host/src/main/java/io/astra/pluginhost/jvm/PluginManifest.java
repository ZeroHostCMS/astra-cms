package io.astra.pluginhost.jvm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import io.astra.spi.i18n.Catalog;
import io.astra.spi.i18n.InvalidArgumentException;
import io.astra.spi.i18n.Message;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code META-INF/astra-app.yaml} of a Tier 1 jar: identity, the extension point it implements, the network origins
 * it may reach, and its runtime budget.
 */
public record PluginManifest(
        String id,
        String version,
        String entrypoint,
        String spi,
        List<String> network,
        Duration timeout,
        Duration httpTimeout,
        int maxConcurrency,
        double failureRate,
        Duration failureWindow,
        Map<String, String> config,
        Catalog messages) {

    public static final String PATH = "META-INF/astra-app.yaml";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    public String identity() { return id + "@" + version; }

    /** The manifest in a jar's entries, with the sentences the plugin ships in {@link Catalog#PATH}. */
    static PluginManifest of(Map<String, byte[]> entries) {
        byte[] yaml = entries.get(PATH);
        if (yaml == null) throw new InvalidArgumentException(Message.of("plugin.jar.no-manifest", "path", PATH));
        PluginManifest manifest = parse(yaml);
        Map<Locale, byte[]> files = new LinkedHashMap<>();
        for (Locale locale : Catalog.SYSTEM_LOCALES) {
            byte[] file = entries.get(Catalog.file(locale));
            if (file != null) files.put(locale, file);
        }
        Catalog messages = Catalog.of(files);
        for (Locale locale : files.keySet()) {
            for (String code : messages.codes(locale)) {
                // Its own prefix keeps a plugin from passing off a sentence as the platform's or another plugin's.
                if (!code.startsWith(manifest.id() + ".")) {
                    throw new InvalidArgumentException(Message.of("plugin.messages.prefix", "code", code, "prefix", manifest.id() + "."));
                }
            }
        }
        return new PluginManifest(manifest.id, manifest.version, manifest.entrypoint, manifest.spi, manifest.network, manifest.timeout, manifest.httpTimeout,
                manifest.maxConcurrency, manifest.failureRate, manifest.failureWindow, manifest.config, messages);
    }

    public static PluginManifest parse(byte[] yaml) {
        JsonNode root;
        try {
            root = YAML.readTree(yaml);
        } catch (IOException e) {
            throw new InvalidArgumentException(Message.of("plugin.manifest.invalid-yaml", "cause", e.getMessage()), e);
        }
        if (root == null || !root.isObject()) throw new InvalidArgumentException(Message.of("plugin.manifest.empty"));
        String tier = root.path("tier").asText("");
        if (!"isolated-jvm".equals(tier)) throw new InvalidArgumentException(Message.of("plugin.manifest.tier", "tier", tier));
        List<String> network = new ArrayList<>();
        for (JsonNode n : root.path("capabilities").path("network")) network.add(origin(n.asText()));
        JsonNode runtime = root.path("runtime");
        JsonNode breaker = runtime.path("circuit-breaker");
        Map<String, String> config = new LinkedHashMap<>();
        root.path("config").properties().forEach(e -> config.put(e.getKey(), e.getValue().asText()));
        Duration timeout = duration(runtime.path("timeout").asText("300ms"));
        Duration http = runtime.has("http-timeout") ? duration(runtime.path("http-timeout").asText()) : timeout;
        return new PluginManifest(
                required(root, "id"), required(root, "version"), required(root, "entrypoint"), required(root, "spi"),
                List.copyOf(network),
                timeout,
                http.compareTo(timeout) < 0 ? http : timeout,
                runtime.path("max-concurrency").asInt(32),
                breaker.path("failure-rate").asDouble(0.5),
                duration(breaker.path("window").asText("30s")),
                Map.copyOf(config),
                Catalog.of(Map.of()));
    }

    /** {@code scheme://host[:port]} of a URL, the unit {@code capabilities.network} grants. */
    public static String origin(String url) {
        URI uri = URI.create(url.trim());
        if (uri.getScheme() == null || uri.getHost() == null) throw new InvalidArgumentException(Message.of("plugin.manifest.origin", "url", url));
        return uri.getScheme().toLowerCase() + "://" + uri.getHost().toLowerCase() + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
    }

    static Duration duration(String text) {
        String t = text.trim();
        if (t.endsWith("ms")) return Duration.ofMillis(Long.parseLong(t.substring(0, t.length() - 2)));
        if (t.endsWith("s")) return Duration.ofSeconds(Long.parseLong(t.substring(0, t.length() - 1)));
        throw new InvalidArgumentException(Message.of("plugin.manifest.duration", "text", text));
    }

    private static String required(JsonNode root, String field) {
        String v = root.path(field).asText("");
        if (v.isBlank()) throw new InvalidArgumentException(Message.of("plugin.manifest.missing", "field", field));
        return v;
    }
}
