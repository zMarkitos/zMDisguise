package dev.zm.disguise.config;

import dev.zm.disguise.zMDisguise;

import java.io.File;
import java.io.InputStream;

/**
 * Versioned migration entry points for the backend configuration files.
 *
 * <p>The migration is idempotent: files already at the current version are not
 * touched. Missing keys are filled from the bundled resources while all user
 * values, including translations, are preserved.</p>
 */
public final class ConfigMigrator {

    /** v2 adds proxy/network/validation/LuckPerms/performance options. */
    public static final int CONFIG_VERSION = 2;
    /** v2 adds validation, search, usage and error messages. */
    public static final int LANGUAGE_VERSION = 2;

    private static final String LANGUAGE_PATTERN = "lang_[A-Za-z0-9_-]{1,32}\\.yml";

    private ConfigMigrator() {
    }

    public static boolean migrateConfig(zMDisguise plugin) {
        File file = new File(plugin.getDataFolder(), "config.yml");
        try (InputStream defaults = plugin.getResource("config.yml")) {
            YamlMigrator.Result result = YamlMigrator.migrate(file, defaults, CONFIG_VERSION,
                    "config-version", plugin.getLogger(), "config.yml");
            return result.status() == YamlMigrator.Status.MIGRATED;
        } catch (Throwable t) {
            plugin.getLogger().warning("[Migration] config.yml migration failed safely: " + t.getMessage());
            return false;
        }
    }

    /** Migrates every language file that already exists in the data folder. */
    public static void migrateInstalledLanguages(zMDisguise plugin) {
        File directory = new File(plugin.getDataFolder(), "langs");
        File[] files = directory.listFiles();
        if (files == null) return;

        for (File file : files) {
            if (!file.isFile() || !file.getName().matches(LANGUAGE_PATTERN)) continue;
            migrateLanguageFile(plugin, file);
        }
    }

    public static boolean migrateLanguageFile(zMDisguise plugin, File file) {
        if (file == null || !file.exists()) return false;

        String name = file.getName();
        String resourcePath = "langs/" + name;
        InputStream defaults = plugin.getResource(resourcePath);
        if (defaults == null) {
            // Custom language files are preserved, but receive any missing
            // keys from English so the player never sees "Message not found".
            defaults = plugin.getResource("langs/lang_EN.yml");
            if (defaults != null) {
                plugin.getLogger().info("[Migration] Using English defaults for custom language " + name + ".");
            }
        }

        try {
            YamlMigrator.Result result = YamlMigrator.migrate(file, defaults, LANGUAGE_VERSION,
                    "message-version", plugin.getLogger(), name);
            return result.status() == YamlMigrator.Status.MIGRATED;
        } catch (Throwable t) {
            plugin.getLogger().warning("[Migration] " + name + " migration failed safely: " + t.getMessage());
            return false;
        } finally {
            if (defaults != null) {
                try {
                    defaults.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** Language codes are used in file names, so never allow path traversal. */
    public static String sanitizeLanguage(String language) {
        if (language == null) return "EN";
        String cleaned = language.trim();
        if (!cleaned.matches("[A-Za-z0-9_-]{1,32}")) return "EN";
        return cleaned;
    }
}
