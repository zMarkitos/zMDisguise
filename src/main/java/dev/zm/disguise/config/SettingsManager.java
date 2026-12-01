package dev.zm.disguise.config;

import dev.zm.disguise.zMDisguise;
import org.bukkit.configuration.file.FileConfiguration;

public class SettingsManager {

    private final zMDisguise plugin;
    private FileConfiguration guisConfig;
    private java.io.File guisFile;

    private static final String PERMISSION_USE = "zmdisguise.use";
    private static final String PERMISSION_ADMIN = "zmdisguise.admin";
    private static final String PERMISSION_NOTIFY = "zmdisguise.notify";
    private static final String PERMISSION_RELOAD = "zmdisguise.reload";

    public SettingsManager(zMDisguise plugin) {
        this.plugin = plugin;
        plugin.saveDefaultConfig();
        // Migrate before Bukkit reads the values used by the rest of onEnable.
        ConfigMigrator.migrateConfig(plugin);
        plugin.reloadConfig();
        loadGuis();
    }

    private void loadGuis() {
        guisFile = new java.io.File(plugin.getDataFolder(), "guis.yml");
        if (!guisFile.exists()) {
            plugin.saveResource("guis.yml", false);
        }
        guisConfig = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(guisFile);
    }

    public void reload() {
        ConfigMigrator.migrateConfig(plugin);
        plugin.reloadConfig();
        loadGuis();
        MessageManager.clearCache();
    }

    private FileConfiguration cfg() {
        return plugin.getConfig();
    }

    private FileConfiguration guis() {
        return guisConfig;
    }

    public String getLanguage() {
        return cfg().getString("language", "ES");
    }

    public boolean keepDisguiseOnRelog() {
        return cfg().getBoolean("keep-disguise-on-relog", false);
    }

    public boolean notifyAdmins() {
        return cfg().getBoolean("notify-admins", true);
    }

    public String getPermissionUse() {
        return PERMISSION_USE;
    }

    public String getPermissionAdmin() {
        return PERMISSION_ADMIN;
    }

    public String getPermissionNotify() {
        return PERMISSION_NOTIFY;
    }

    public String getPermissionReload() {
        return PERMISSION_RELOAD;
    }

    public boolean isBossBarEnabled() {
        return cfg().getBoolean("bossbar.enabled", true);
    }

    public String getBossBarTitle() {
        return cfg().getString("bossbar.title", "&6Disguised as {name}");
    }

    public String getBossBarColor() {
        return cfg().getString("bossbar.color", "YELLOW");
    }

    public String getBossBarStyle() {
        return cfg().getString("bossbar.style", "SOLID");
    }

    public double getBossBarProgress() {
        return cfg().getDouble("bossbar.progress", 1.0);
    }

    public int getBossBarInterval() {
        return Math.max(5, cfg().getInt("bossbar.update-interval", 20));
    }

    public int getSkinCacheTtlSeconds() {
        return Math.max(60, Math.min(604_800, cfg().getInt("performance.skin-cache-ttl-seconds", 3600)));
    }

    public int getSkinCacheMaxSize() {
        return Math.max(64, Math.min(50_000, cfg().getInt("performance.skin-cache-max-size", 2000)));
    }

    /** How long a failed/empty skin lookup is remembered before retrying. */
    public int getSkinNegativeCacheSeconds() {
        return Math.max(10, Math.min(900,
                cfg().getInt("performance.skin-negative-cache-seconds", 60)));
    }

    /** Worker threads used for skin/network resolution. */
    public int getSkinRequestThreads() {
        return Math.max(2, Math.min(8,
                cfg().getInt("performance.skin-request-threads", 4)));
    }

    public int getDirectoryCacheSeconds() {
        return Math.max(30, Math.min(86_400, cfg().getInt("performance.directory-cache-seconds", 300)));
    }

    public int getMaxDirectoryEntries() {
        return Math.max(100, Math.min(20_000, cfg().getInt("performance.max-directory-entries", 2000)));
    }

    public boolean requireExistingAccount() {
        return cfg().getBoolean("validation.require-existing-account", true);
    }

    public boolean blockOnlineTargets() {
        return cfg().getBoolean("validation.block-online-targets", true);
    }

    public boolean applyLuckPerms() {
        return cfg().getBoolean("luckperms.copy-target-identity", true);
    }

    public int getMaxSavedDisguises() {
        return Math.max(1, Math.min(1000, cfg().getInt("validation.max-saved-disguises", 27)));
    }

    public boolean isNetworkMode() {
        return cfg().getBoolean("network.enabled", false);
    }

    public int getNetworkSyncTimeoutMs() {
        return Math.max(250, Math.min(10_000, cfg().getInt("network.sync-timeout-ms", 1500)));
    }

    public int getNetworkHeartbeatSeconds() {
        return Math.max(2, Math.min(60, cfg().getInt("network.heartbeat-seconds", 5)));
    }

    public boolean requireSyncNonce() {
        return cfg().getBoolean("network.require-sync-nonce", true);
    }

    public boolean isActionBarEnabled() {
        return cfg().getBoolean("actionbar.enabled", true);
    }

    public String getActionBarMessage() {
        return cfg().getString("actionbar.message", "&6{prefix}{name}");
    }

    public int getActionBarInterval() {
        return Math.max(5, cfg().getInt("actionbar.update-interval", 20));
    }

    public String getMenuTitle(String menuKey) {
        return guis().getString("menus." + menuKey + ".title", menuKey);
    }

    public int getMenuSize(String menuKey) {
        int raw = guis().getInt("menus." + menuKey + ".size", 27);
        int rows = Math.max(1, Math.min(6, (int) Math.ceil(raw / 9.0)));
        return rows * 9;
    }

    public int getMenuSlot(String menuKey, String itemKey) {
        int slot = guis().getInt("menus." + menuKey + ".slots." + itemKey + ".slot", -1);
        return slot >= 0 && slot < getMenuSize(menuKey) ? slot : -1;
    }

    public String getMenuItemMaterial(String menuKey, String itemKey) {
        return guis().getString("menus." + menuKey + ".slots." + itemKey + ".material", "STONE");
    }

    public String getMenuItemName(String menuKey, String itemKey) {
        return guis().getString("menus." + menuKey + ".slots." + itemKey + ".name", itemKey);
    }

    public java.util.List<String> getMenuItemLore(String menuKey, String itemKey) {
        return guis().getStringList("menus." + menuKey + ".slots." + itemKey + ".lore");
    }
}
