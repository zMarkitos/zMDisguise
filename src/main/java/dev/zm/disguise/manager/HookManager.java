package dev.zm.disguise.manager;

import dev.zm.disguise.zMDisguise;
import org.bukkit.Bukkit;

/**
 * Activates optional integrations only when the corresponding plugin exists.
 */
public class HookManager {

    private final SkinManager skinManager;
    private LuckPermsManager luckPermsManager;
    private PlaceholderManager placeholderManager;

    public HookManager(zMDisguise plugin) {
        skinManager = new SkinManager(plugin);
        if (Bukkit.getPluginManager().getPlugin("SkinsRestorer") != null) {
            skinManager.register();
        }

        if (Bukkit.getPluginManager().getPlugin("LuckPerms") != null) {
            luckPermsManager = new LuckPermsManager();
            luckPermsManager.register();
        }

        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            placeholderManager = new PlaceholderManager();
            placeholderManager.register();
        }
    }

    public LuckPermsManager getLuckPermsManager() {
        return luckPermsManager;
    }

    public PlaceholderManager getPlaceholderManager() {
        return placeholderManager;
    }

    public SkinManager getSkinManager() {
        return skinManager;
    }

    public boolean hasLuckPerms() {
        return luckPermsManager != null && luckPermsManager.isEnabled();
    }

    public boolean hasPlaceholderAPI() {
        return placeholderManager != null && placeholderManager.isEnabled();
    }

    public boolean hasSkinsRestorer() {
        return skinManager.isEnabled();
    }
}
