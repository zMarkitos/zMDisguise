package dev.zm.disguise.velocity;

import org.slf4j.Logger;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal proxy settings. The proxy only keeps active state and handshakes;
 * player-facing configuration lives on the backend.
 */
public final class ProxyConfig {

    private final Class<?> owner;
    private final Path dataDirectory;
    private final Logger logger;

    private volatile Map<String, Object> config = Map.of();
    private volatile Map<String, Object> languageMessages = Map.of();
    private volatile String language = "EN";

    public ProxyConfig(Class<?> owner, Path dataDirectory, Logger logger) {
        this.owner = owner;
        this.dataDirectory = dataDirectory;
        this.logger = logger;
    }

    public synchronized void load() {
        try {
            Files.createDirectories(dataDirectory);
        } catch (IOException e) {
            logger.warn("Could not create data directory: {}", e.getMessage());
        }
        Path configPath = copyDefault("config.yml", dataDirectory.resolve("config.yml"));
        config = merge(loadResource("config.yml"), loadYaml(configPath));
        language = sanitizeLanguage(getString("language", "EN"));
        languageMessages = loadLanguageMessages(language);
    }

    /** Language code currently used by proxy-side messages. */
    public String language() {
        return language;
    }

    /**
     * Looks up a proxy message from the bundled {@code langs/lang_<code>.yml}
     * file. Missing keys/codes always fall back to English, never to a
     * hardcoded command string.
     */
    public String message(String key, String fallback) {
        Object value = getPath(languageMessages, key);
        return value == null ? fallback : String.valueOf(value);
    }

    private Map<String, Object> loadLanguageMessages(String code) {
        String upper = code.toUpperCase(Locale.ROOT);
        String lower = code.toLowerCase(Locale.ROOT);
        for (String candidate : new String[] {code, upper, lower, "EN"}) {
            Map<String, Object> root = loadResource("langs/lang_" + candidate + ".yml");
            if (!root.isEmpty()) return root;
        }
        return Map.of();
    }

    private static String sanitizeLanguage(String language) {
        if (language == null) return "EN";
        String cleaned = language.trim();
        return cleaned.matches("[A-Za-z0-9_-]{1,32}") ? cleaned : "EN";
    }

    public boolean keepOnRelog() {
        return getBoolean("keep-disguise-on-relog", true);
    }

    public boolean warnUnsupportedServer() {
        return getBoolean("proxy.warn-unsupported-server", true);
    }

    public String unsupportedServerMessage() {
        return getString("proxy.unsupported-server-message",
                "&#FF8C00This server does not support disguises (zMDisguise is not installed).");
    }

    public long handshakeTimeoutMillis() {
        return Math.max(250L, Math.min(5000L, getInt("proxy.handshake-timeout-ms", 1000)));
    }

    public long companionTimeoutMillis() {
        return Math.max(5000L, Math.min(60_000L, getInt("proxy.companion-timeout-ms", 15000)));
    }

    private String getString(String path, String fallback) {
        Object value = getPath(config, path);
        return value == null ? fallback : String.valueOf(value);
    }

    private boolean getBoolean(String path, boolean fallback) {
        Object value = getPath(config, path);
        if (value instanceof Boolean bool) return bool;
        if (value != null) return Boolean.parseBoolean(String.valueOf(value));
        return fallback;
    }

    private int getInt(String path, int fallback) {
        Object value = getPath(config, path);
        if (value instanceof Number number) return number.intValue();
        try {
            return value == null ? fallback : Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private Path copyDefault(String resource, Path target) {
        if (Files.exists(target)) return target;
        try (InputStream input = owner.getClassLoader().getResourceAsStream(resource)) {
            if (input == null) {
                logger.warn("Bundled resource not found: {}", resource);
                return target;
            }
            Files.createDirectories(target.getParent());
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            logger.warn("Could not save default resource {}: {}", resource, e.getMessage());
        }
        return target;
    }

    private Map<String, Object> loadResource(String resource) {
        try (InputStream input = owner.getClassLoader().getResourceAsStream(resource)) {
            if (input == null) return Map.of();
            return readYaml(input);
        } catch (Exception e) {
            logger.warn("Could not read bundled {}: {}", resource, e.getMessage());
            return Map.of();
        }
    }

    private Map<String, Object> loadYaml(Path path) {
        if (!Files.exists(path)) return Map.of();
        try (InputStream input = Files.newInputStream(path)) {
            return readYaml(input);
        } catch (Exception e) {
            logger.warn("Could not read {}: {}", path.getFileName(), e.getMessage());
            return Map.of();
        }
    }

    private Map<String, Object> readYaml(InputStream input) {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(2_000_000);
        Object loaded = new Yaml(new SafeConstructor(options)).load(input);
        if (!(loaded instanceof Map<?, ?> map)) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    private static Map<String, Object> merge(Map<String, Object> base, Map<String, Object> override) {
        Map<String, Object> result = new LinkedHashMap<>(base);
        for (Map.Entry<String, Object> entry : override.entrySet()) {
            Object current = result.get(entry.getKey());
            Object value = entry.getValue();
            if (current instanceof Map<?, ?> currentMap && value instanceof Map<?, ?> valueMap) {
                result.put(entry.getKey(), merge(castMap(currentMap), castMap(valueMap)));
            } else {
                result.put(entry.getKey(), value);
            }
        }
        return result;
    }

    private static Map<String, Object> castMap(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    private static Object getPath(Map<String, Object> root, String path) {
        Object current = root;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> map)) return null;
            current = map.get(part);
        }
        return current;
    }
}
