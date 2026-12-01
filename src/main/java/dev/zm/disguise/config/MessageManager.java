package dev.zm.disguise.config;

import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.util.Text;
import dev.zm.disguise.zMDisguise;
import net.kyori.adventure.text.Component;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

public class MessageManager {

    private final zMDisguise plugin;
    private FileConfiguration langConfig;

    public MessageManager(zMDisguise plugin) {
        this.plugin = plugin;
        load();
    }

    public void load() {
        String lang = ConfigMigrator.sanitizeLanguage(plugin.getConfig().getString("language", "EN"));
        String resourcePath = "langs/lang_" + lang + ".yml";
        File langFile = new File(plugin.getDataFolder(), resourcePath);

        // Also accept lowercase language codes such as "en".
        if (!langFile.exists() && plugin.getResource(resourcePath) == null) {
            String upperPath = "langs/lang_" + lang.toUpperCase(java.util.Locale.ROOT) + ".yml";
            if (plugin.getResource(upperPath) != null) {
                lang = lang.toUpperCase(java.util.Locale.ROOT);
                resourcePath = upperPath;
                langFile = new File(plugin.getDataFolder(), resourcePath);
            }
        }

        // Save default lang file from JAR if missing.
        if (!langFile.exists()) {
            try {
                plugin.saveResource(resourcePath, false);
            } catch (IllegalArgumentException e) {
                // Fallback to English, then Spanish (legacy default).
                if (plugin.getResource("langs/lang_EN.yml") != null) {
                    resourcePath = "langs/lang_EN.yml";
                } else {
                    resourcePath = "langs/lang_ES.yml";
                }
                plugin.saveResource(resourcePath, false);
                langFile = new File(plugin.getDataFolder(), resourcePath);
            }
        }

        // Migrate the active file (and any other installed language files)
        // before loading it. Values and translations are preserved.
        ConfigMigrator.migrateLanguageFile(plugin, langFile);
        ConfigMigrator.migrateInstalledLanguages(plugin);

        FileConfiguration loaded;
        try {
            loaded = YamlConfiguration.loadConfiguration(langFile);
        } catch (Throwable t) {
            plugin.getLogger().warning("Could not load " + resourcePath + ": " + t.getMessage()
                    + "; using bundled defaults.");
            loaded = new YamlConfiguration();
        }

        // Load defaults from the JAR. If the server runs a custom language,
        // fall back to English defaults so missing keys still have text.
        InputStream defaultStream = plugin.getResource(resourcePath);
        if (defaultStream == null) {
            defaultStream = plugin.getResource("langs/lang_EN.yml");
        }
        if (defaultStream != null) {
            try (InputStreamReader reader = new InputStreamReader(defaultStream, StandardCharsets.UTF_8)) {
                YamlConfiguration defaults = YamlConfiguration.loadConfiguration(reader);
                loaded.setDefaults(defaults);
            } catch (Throwable t) {
                plugin.getLogger().warning("Could not read bundled language defaults: " + t.getMessage());
            }
        }

        this.langConfig = loaded;
    }

    public String getString(String path) {
        if (langConfig == null) return "&#FF4444Message not found: " + path;
        String message = langConfig.getString(path, "&#FF4444Message not found: " + path);
        if (message == null) message = "&#FF4444Message not found: " + path;
        String prefix = langConfig.getString("prefix", "");
        if (prefix == null) prefix = "";
        return message.replace("{prefix_plugin}", prefix);
    }

    public Component get(String path) {
        return colorize(getString(path));
    }

    public Component get(String path, Player player, DisguiseProfile profile) {
        String raw = getString(path);
        raw = applyPlaceholders(raw, player, profile);
        return colorize(raw);
    }

    public Component get(String path, String... replacements) {
        String raw = getString(path);
        if (replacements == null) return colorize(raw);
        for (int i = 0; i < replacements.length - 1; i += 2) {
            String token = replacements[i];
            String value = replacements[i + 1];
            if (token == null || value == null) continue;
            // Literal replacement only: user-provided names must never be
            // interpreted as regex/group references.
            raw = raw.replace("{" + token + "}", value);
        }
        return colorize(raw);
    }

    public List<Component> getList(String path) {
        List<String> list = langConfig != null ? langConfig.getStringList(path) : Collections.emptyList();
        if (list == null || list.isEmpty())
            return Collections.singletonList(colorize("&#FF4444List not found: " + path));
        return list.stream().map(MessageManager::colorize).collect(Collectors.toList());
    }

    public String getRaw(String path, Player player, DisguiseProfile profile) {
        return applyPlaceholders(getString(path), player, profile);
    }

    public static Component colorizeCached(String raw) {
        return Text.colorizeCached(raw);
    }

    public static void clearCache() {
        Text.clearCache();
    }

    public static Component colorize(String raw) {
        return Text.colorize(raw);
    }

    /**
     * Applies internal placeholders to a raw string.
     */
    public static String applyPlaceholders(String raw, Player player, DisguiseProfile profile) {
        if (raw == null)
            return "";

        String realName = realName(player);
        raw = raw.replace("{real_name}", realName);
        if (profile != null) {
            raw = raw.replace("{name}",
                    profile.getName() != null ? profile.getName() : realName);
            raw = raw.replace("{prefix}", profile.getPrefix() != null ? profile.getPrefix() : "");
            raw = raw.replace("{suffix}", profile.getSuffix() != null ? profile.getSuffix() : "");
            raw = raw.replace("{group}", profile.getPrimaryGroup() != null ? profile.getPrimaryGroup() : "");
            raw = raw.replace("{skin}",
                    profile.getSkin() != null ? profile.getSkin() : realName);
        }
        return raw;
    }

    private static String realName(Player player) {
        if (player == null) return "";
        zMDisguise instance = zMDisguise.getInstance();
        if (instance != null && instance.getDisguiseManager() != null) {
            return instance.getDisguiseManager().getRealName(player);
        }
        return player.getName();
    }
}
