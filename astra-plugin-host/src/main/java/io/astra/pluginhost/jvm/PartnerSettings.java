package io.astra.pluginhost.jvm;

import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * What the operator of the server has entered for one tenant's account at a partner, such as credentials. Each value is a
 * file {@code <tenant>.<plugin id>.<name>} in one directory, which is how a Kubernetes Secret is mounted; nothing is kept
 * in the database, in the environment or on a command line. Neither a tenant nor a name has a dot, so a file belongs to
 * one tenant and one plugin whatever the plugin is called. Files are read when a call asks, so a new shop needs no restart.
 */
final class PartnerSettings {

    private static final Logger LOG = Logger.getLogger(PartnerSettings.class);

    /** For a host that has none. */
    static final PartnerSettings NONE = new PartnerSettings(null);

    private final Path directory;

    PartnerSettings(Path directory) { this.directory = directory; }

    Map<String, String> of(String tenant, String plugin) {
        if (directory == null || tenant.indexOf('.') >= 0) return Map.of();
        String prefix = tenant + "." + plugin + ".";
        Map<String, String> found = new TreeMap<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, f -> f.getFileName().toString().startsWith(prefix))) {
            for (Path file : files) {
                String name = file.getFileName().toString().substring(prefix.length());
                if (name.isEmpty() || name.indexOf('.') >= 0) continue;   // of a plugin whose ID goes on after a dot
                try {
                    found.put(name, Files.readString(file).strip());   // editors end a file with a new line
                } catch (IOException e) {
                    LOG.warnf("setting %s cannot be read: %s", file.getFileName(), e.getClass().getSimpleName());
                }
            }
        } catch (NoSuchFileException | NotDirectoryException e) {
            return Map.of();
        } catch (IOException | DirectoryIteratorException e) {
            LOG.warnf("the settings for partners in %s cannot be read: %s", directory, e.getClass().getSimpleName());
        }
        return new Values(Map.copyOf(found));
    }

    /** Shows which settings there are and never what they are, wherever it is printed. */
    private static final class Values extends AbstractMap<String, String> {
        private final Map<String, String> values;

        Values(Map<String, String> values) { this.values = values; }

        @Override public String get(Object name) { return name == null ? null : values.get(name); }

        @Override public Set<Entry<String, String>> entrySet() {
            return values.entrySet().stream().<Entry<String, String>>map(Setting::new).collect(Collectors.toUnmodifiableSet());
        }

        @Override public String toString() { return new TreeMap<>(values).navigableKeySet().toString(); }
    }

    private static final class Setting extends AbstractMap.SimpleImmutableEntry<String, String> {
        Setting(Map.Entry<String, String> entry) { super(entry); }

        @Override public String toString() { return getKey(); }
    }
}
