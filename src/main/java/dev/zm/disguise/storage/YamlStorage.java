package dev.zm.disguise.storage;

import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.zMDisguise;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe YAML storage with an in-memory write-back cache.
 *
 * Main-thread callers only touch concurrent maps. Disk writes are coalesced
 * and executed by a single daemon worker, so a busy network never performs
 * blocking file I/O on the server thread.
 */
public class YamlStorage implements StorageService {

    private static final java.util.regex.Pattern VALID_NAME =
            java.util.regex.Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final java.util.regex.Pattern VALID_SAVE_NAME =
            java.util.regex.Pattern.compile("[A-Za-z0-9_]{1,32}");

    private final zMDisguise plugin;
    private final Map<UUID, DisguiseProfile> disguises = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, DisguiseProfile>> saved = new ConcurrentHashMap<>();
    private final AtomicBoolean dirty = new AtomicBoolean(false);

    private File storageFile;
    private ScheduledExecutorService ioExecutor;

    public YamlStorage(zMDisguise plugin) {
        this.plugin = plugin;
    }

    @Override
    public void initialize() {
        storageFile = new File(plugin.getDataFolder(), "disguises.yml");
        try {
            if (!plugin.getDataFolder().exists()) plugin.getDataFolder().mkdirs();
            if (!storageFile.exists()) storageFile.createNewFile();
        } catch (IOException e) {
            plugin.getLogger().severe("Could not create disguises.yml: " + e.getMessage());
        }
        loadFile();

        ioExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "zMDisguise-Storage");
            t.setDaemon(true);
            return t;
        });
        ioExecutor.scheduleWithFixedDelay(this::flushIfDirty, 5, 5, TimeUnit.SECONDS);
    }

    private void loadFile() {
        if (storageFile == null || !storageFile.exists()) return;
        FileConfiguration config = YamlConfiguration.loadConfiguration(storageFile);
        try {
            for (String key : config.getKeys(false)) {
                if ("saved".equals(key)) continue;
                try {
                    UUID uuid = UUID.fromString(key);
                    DisguiseProfile profile = readProfile(config, key, uuid);
                    if (profile != null && profile.getName() != null) disguises.put(uuid, profile);
                } catch (IllegalArgumentException ignored) {
                }
            }

            ConfigurationSection savedSection = config.getConfigurationSection("saved");
            if (savedSection != null) {
                for (String rawUuid : savedSection.getKeys(false)) {
                    UUID uuid;
                    try {
                        uuid = UUID.fromString(rawUuid);
                    } catch (IllegalArgumentException e) {
                        continue;
                    }
                    ConfigurationSection userSection = savedSection.getConfigurationSection(rawUuid);
                    if (userSection == null) continue;
                    Map<String, DisguiseProfile> profiles = new ConcurrentHashMap<>();
                    for (String saveName : userSection.getKeys(false)) {
                        if (!VALID_SAVE_NAME.matcher(saveName).matches()) continue;
                        DisguiseProfile profile = readProfile(config,
                                "saved." + rawUuid + "." + saveName, uuid);
                        if (profile != null && profile.getName() != null) {
                            profiles.put(saveName.toLowerCase(Locale.ROOT), profile);
                        }
                    }
                    if (!profiles.isEmpty()) saved.put(uuid, profiles);
                }
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("Could not fully read disguises.yml: " + t.getMessage());
        }
    }

    private DisguiseProfile readProfile(FileConfiguration config, String path, UUID uuid) {
        if (!config.contains(path)) return null;
        String name = config.getString(path + ".name");
        if (name == null || !VALID_NAME.matcher(name).matches()) return null;
        DisguiseProfile profile = new DisguiseProfile(uuid);
        profile.setName(name);
        profile.setSkin(config.getString(path + ".skin"));
        profile.setPrefix(config.getString(path + ".prefix"));
        profile.setSuffix(config.getString(path + ".suffix"));
        profile.setPrimaryGroup(config.getString(path + ".primaryGroup"));
        profile.setTextureValue(config.getString(path + ".textureValue"));
        profile.setTextureSignature(config.getString(path + ".textureSignature"));
        String target = config.getString(path + ".targetUuid");
        if (target != null && !target.isEmpty()) {
            try {
                profile.setTargetUuid(UUID.fromString(target));
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (config.contains(path + ".groups")) {
            profile.setGroups(config.getStringList(path + ".groups"));
        } else if (config.contains(path + ".group")) {
            String g = config.getString(path + ".group");
            profile.setPrimaryGroup(g);
            profile.addGroup(g);
        }
        return profile;
    }

    private void writeProfile(FileConfiguration config, String path, DisguiseProfile profile) {
        config.set(path + ".name", profile.getName());
        config.set(path + ".skin", profile.getSkin());
        config.set(path + ".prefix", profile.getPrefix());
        config.set(path + ".suffix", profile.getSuffix());
        config.set(path + ".primaryGroup", profile.getPrimaryGroup());
        config.set(path + ".groups", profile.getGroups());
        config.set(path + ".targetUuid", profile.getTargetUuid() != null
                ? profile.getTargetUuid().toString() : null);
        config.set(path + ".textureValue", profile.getTextureValue());
        config.set(path + ".textureSignature", profile.getTextureSignature());
    }

    @Override
    public void save(UUID playerUuid, DisguiseProfile profile) {
        if (playerUuid == null || profile == null) return;
        disguises.put(playerUuid, profile.copy());
        dirty.set(true);
    }

    @Override
    public DisguiseProfile load(UUID playerUuid) {
        DisguiseProfile profile = disguises.get(playerUuid);
        return profile != null ? profile.copy() : null;
    }

    @Override
    public void delete(UUID playerUuid) {
        if (playerUuid == null) return;
        disguises.remove(playerUuid);
        dirty.set(true);
    }

    @Override
    public void saveSavedProfile(UUID playerUuid, String saveName, DisguiseProfile profile) {
        if (playerUuid == null || saveName == null || profile == null) return;
        if (!VALID_SAVE_NAME.matcher(saveName).matches()) return;
        DisguiseProfile copy = profile.copy();
        // A saved disguise is always user-owned; it must be sent to the proxy
        // again when equipped, even if it was captured from a proxy sync.
        copy.setProxySourced(false);
        saved.computeIfAbsent(playerUuid, k -> new ConcurrentHashMap<>())
                .put(saveName.toLowerCase(Locale.ROOT), copy);
        dirty.set(true);
    }

    @Override
    public Map<String, DisguiseProfile> getSavedProfiles(UUID playerUuid) {
        Map<String, DisguiseProfile> stored = saved.get(playerUuid);
        if (stored == null || stored.isEmpty()) return new HashMap<>();
        Map<String, DisguiseProfile> copy = new HashMap<>(stored.size() * 2);
        stored.forEach((k, v) -> {
            DisguiseProfile profile = v.copy();
            profile.setProxySourced(false);
            copy.put(k, profile);
        });
        return copy;
    }

    @Override
    public void deleteSavedProfile(UUID playerUuid, String saveName) {
        if (playerUuid == null || saveName == null) return;
        Map<String, DisguiseProfile> profiles = saved.get(playerUuid);
        if (profiles != null) {
            profiles.remove(saveName.toLowerCase(Locale.ROOT));
            if (profiles.isEmpty()) saved.remove(playerUuid);
        }
        dirty.set(true);
    }

    private void flushIfDirty() {
        if (!dirty.compareAndSet(true, false)) return;
        try {
            flush();
        } catch (Throwable t) {
            dirty.set(true);
            plugin.getLogger().warning("Failed to save disguises.yml: " + t.getMessage());
        }
    }

    /** Writes a consistent snapshot to disk using an atomic replace. */
    public synchronized void flush() throws IOException {
        if (storageFile == null) return;
        FileConfiguration config = new YamlConfiguration();

        for (Map.Entry<UUID, DisguiseProfile> entry : disguises.entrySet()) {
            writeProfile(config, entry.getKey().toString(), entry.getValue());
        }
        for (Map.Entry<UUID, Map<String, DisguiseProfile>> user : saved.entrySet()) {
            for (Map.Entry<String, DisguiseProfile> entry : user.getValue().entrySet()) {
                writeProfile(config, "saved." + user.getKey() + "." + entry.getKey(), entry.getValue());
            }
        }

        File temp = new File(storageFile.getParentFile(), storageFile.getName() + ".tmp");
        config.save(temp);
        try {
            Files.move(temp.toPath(), storageFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFailure) {
            Files.move(temp.toPath(), storageFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override
    public void close() {
        if (ioExecutor != null) {
            ioExecutor.shutdownNow();
            ioExecutor = null;
        }
        try {
            flush();
        } catch (IOException e) {
            plugin.getLogger().severe("Failed to flush disguises.yml on shutdown: " + e.getMessage());
        }
        disguises.clear();
        saved.clear();
    }
}
