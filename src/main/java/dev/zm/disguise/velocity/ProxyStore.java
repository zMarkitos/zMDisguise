package dev.zm.disguise.velocity;

import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Authoritative proxy disguise state. Only active disguises live here; GUIs,
 * commands and saved disguises belong to the backend plugin.
 */
public final class ProxyStore {

    public record State(String fakeName, UUID targetUuid, String textureValue,
            String textureSignature, String prefix, String suffix, String primaryGroup,
            List<String> groups) {
        public State {
            groups = groups == null ? List.of() : List.copyOf(groups);
        }
    }

    private static final long STATE_TTL_MS = TimeUnit.DAYS.toMillis(7);
    private static final int STATE_MAX = 10_000;

    private final Path dataDirectory;
    private final Logger logger;

    private final Map<UUID, State> states = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastSeen = new ConcurrentHashMap<>();
    private volatile boolean dirty;

    public ProxyStore(Path dataDirectory, Logger logger) {
        this.dataDirectory = dataDirectory;
        this.logger = logger;
    }

    public State get(UUID uuid) {
        return uuid == null ? null : states.get(uuid);
    }

    public void put(UUID uuid, State state) {
        if (uuid == null || state == null) return;
        states.put(uuid, state);
        lastSeen.put(uuid, System.currentTimeMillis());
        dirty = true;
    }

    public State remove(UUID uuid) {
        if (uuid == null) return null;
        State removed = states.remove(uuid);
        lastSeen.remove(uuid);
        if (removed != null) dirty = true;
        return removed;
    }

    public Map<UUID, State> states() {
        return Collections.unmodifiableMap(states);
    }

    public int stateCount() {
        return states.size();
    }

    public void touch(UUID uuid) {
        if (uuid != null && states.containsKey(uuid)) {
            lastSeen.put(uuid, System.currentTimeMillis());
            dirty = true;
        }
    }

    public synchronized void load() {
        Path file = dataDirectory.resolve("proxy-disguises.properties");
        Properties properties = read(file);
        long now = System.currentTimeMillis();
        for (String key : properties.stringPropertyNames()) {
            if (!key.endsWith(".name")) continue;
            String rawUuid = key.substring(0, key.length() - 5);
            try {
                UUID uuid = UUID.fromString(rawUuid);
                states.put(uuid, decode(properties, uuid + ".", properties.getProperty(key)));
                lastSeen.put(uuid, parseLong(properties.getProperty(uuid + ".last"), now));
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    public synchronized void saveIfDirty(Predicate<UUID> online) {
        cleanup(online);
        if (dirty) save();
    }

    public synchronized void saveNow() {
        save();
    }

    public synchronized void cleanup(Predicate<UUID> online) {
        long now = System.currentTimeMillis();

        for (Map.Entry<UUID, Long> entry : lastSeen.entrySet()) {
            if (online.test(entry.getKey())) continue;
            if (now - entry.getValue() > STATE_TTL_MS) {
                states.remove(entry.getKey());
                lastSeen.remove(entry.getKey());
                dirty = true;
            }
        }
        if (states.size() > STATE_MAX) {
            states.keySet().stream()
                    .filter(uuid -> !online.test(uuid))
                    .sorted(Comparator.comparingLong(uuid ->
                            lastSeen.getOrDefault(uuid, 0L)))
                    .limit(states.size() - STATE_MAX)
                    .toList()
                    .forEach(uuid -> {
                        states.remove(uuid);
                        lastSeen.remove(uuid);
                    });
            dirty = true;
        }
    }

    private State decode(Properties properties, String prefix, String fakeName) {
        String target = properties.getProperty(prefix + "target", "");
        UUID targetUuid = null;
        if (!target.isEmpty()) {
            try {
                targetUuid = UUID.fromString(target);
            } catch (IllegalArgumentException ignored) {
            }
        }
        List<String> groups = new ArrayList<>();
        String rawGroups = properties.getProperty(prefix + "groups", "");
        if (!rawGroups.isEmpty()) {
            Collections.addAll(groups, rawGroups.split(","));
        }
        return new State(fakeName,
                targetUuid,
                properties.getProperty(prefix + "texture", ""),
                properties.getProperty(prefix + "signature", ""),
                properties.getProperty(prefix + "prefix", ""),
                properties.getProperty(prefix + "suffix", ""),
                properties.getProperty(prefix + "primary", ""),
                groups);
    }

    private void save() {
        Properties properties = new Properties();
        for (Map.Entry<UUID, State> entry : states.entrySet()) {
            encode(properties, entry.getKey().toString() + ".", entry.getValue());
            properties.setProperty(entry.getKey() + ".last",
                    Long.toString(lastSeen.getOrDefault(entry.getKey(), System.currentTimeMillis())));
        }
        if (write(dataDirectory.resolve("proxy-disguises.properties"), properties)) {
            dirty = false;
        }
    }

    private void encode(Properties properties, String prefix, State state) {
        properties.setProperty(prefix + "name", nullSafe(state.fakeName()));
        properties.setProperty(prefix + "target",
                state.targetUuid() != null ? state.targetUuid().toString() : "");
        properties.setProperty(prefix + "texture", nullSafe(state.textureValue()));
        properties.setProperty(prefix + "signature", nullSafe(state.textureSignature()));
        properties.setProperty(prefix + "prefix", nullSafe(state.prefix()));
        properties.setProperty(prefix + "suffix", nullSafe(state.suffix()));
        properties.setProperty(prefix + "primary", nullSafe(state.primaryGroup()));
        properties.setProperty(prefix + "groups", String.join(",", state.groups()));
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }

    private Properties read(Path file) {
        Properties properties = new Properties();
        if (!Files.exists(file)) return properties;
        try (InputStream input = Files.newInputStream(file)) {
            properties.load(input);
        } catch (IOException e) {
            logger.warn("Could not read {}: {}", file.getFileName(), e.getMessage());
        }
        return properties;
    }

    private boolean write(Path file, Properties properties) {
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            try (OutputStream output = Files.newOutputStream(temp)) {
                properties.store(output, "zMDisguise proxy state");
            }
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailure) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException e) {
            logger.warn("Could not save {}: {}", file.getFileName(), e.getMessage());
            return false;
        }
    }

    private static long parseLong(String raw, long fallback) {
        if (raw == null || raw.isEmpty()) return fallback;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
