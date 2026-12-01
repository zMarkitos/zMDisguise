package dev.zm.disguise.api;

import com.destroystokyo.paper.profile.PlayerProfile;
import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.zMDisguise;
import org.bukkit.entity.Player;

/**
 * Public API for zMDisguise.
 * Other plugins can access disguise state using this class.
 *
 * DisguiseAPI.isDisguised(player);
 * DisguiseAPI.getDisguise(player);
 * DisguiseAPI.applyDisguise(player, profile);
 * DisguiseAPI.removeDisguise(player);
 */
public class DisguiseAPI {

    private static zMDisguise plugin;

    /** Called internally by zMDisguise on enable. */
    public static void init(zMDisguise pluginInstance) {
        plugin = pluginInstance;
    }

    /**
     * @return true if the player is currently disguised.
     */
    public static boolean isDisguised(Player player) {
        return plugin.getDisguiseManager().isDisguised(player);
    }

    /**
     * @return the active DisguiseProfile for the player, or null if not disguised.
     */
    public static DisguiseProfile getDisguise(Player player) {
        DisguiseProfile profile = plugin.getDisguiseManager().getDisguise(player);
        return profile != null ? profile.copy() : null;
    }

    /**
     * @return the disguised name, or the real name if not disguised.
     */
    public static String getDisguiseName(Player player) {
        DisguiseProfile profile = getDisguise(player);
        return profile != null && profile.getName() != null ? profile.getName() : player.getName();
    }

    /**
     * @return the real account name, even if the player is currently disguised.
     *         This is the same name as {@code OfflinePlayer#getName()}.
     */
    public static String getRealName(Player player) {
        if (player == null) return "";
        PlayerProfile original = plugin.getDisguiseManager().getOriginalProfile(player);
        if (original != null && original.getName() != null && !original.getName().isEmpty()) {
            return original.getName();
        }
        return player.getName();
    }

    /**
     * Resolves an online player by real name or by active disguise name.
     * Other plugins can use this instead of {@code Bukkit.getPlayerExact(name)}
     * when they need to accept the disguised identity.
     */
    public static Player resolvePlayer(String name) {
        return plugin.getDisguiseManager().resolve(name);
    }

    /**
     * @return a copy of the profile captured before the disguise, or null.
     *         The UUID in this profile is always the real account UUID.
     */
    public static PlayerProfile getOriginalProfile(Player player) {
        return player == null ? null : plugin.getDisguiseManager().getOriginalProfile(player);
    }

    /**
     * Applies a DisguiseProfile to a player.
     */
    public static void applyDisguise(Player player, DisguiseProfile profile) {
        plugin.getDisguiseManager().applyDisguise(player, profile);
    }

    /**
     * Removes the disguise from a player and restores their original identity.
     */
    public static void removeDisguise(Player player) {
        plugin.getDisguiseManager().removeDisguise(player);
    }

    /**
     * Forces a visual refresh for a player (re-syncs tablist and nearby players).
     */
    public static void refresh(Player player) {
        plugin.getDisguiseManager().refreshPlayer(player);
    }
}
