package dev.zm.disguise.listener;

import com.destroystokyo.paper.profile.PlayerProfile;
import dev.zm.disguise.manager.DisguiseManager;
import dev.zm.disguise.manager.LuckPermsManager;
import dev.zm.disguise.util.ProfileUtils;
import dev.zm.disguise.zMDisguise;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * Restores the real profile before the player leaves. In network mode the
 * active state belongs to the proxy, so the backend never saves/deletes local
 * storage or sends UNDISGUISE on a server switch.
 */
public class PlayerQuitListener implements Listener {

    private final zMDisguise plugin;
    private final DisguiseManager disguiseManager;

    public PlayerQuitListener(zMDisguise plugin) {
        this.plugin = plugin;
        this.disguiseManager = plugin.getDisguiseManager();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        plugin.getChatInputManager().cancel(player);
        plugin.getRefreshManager().forget(player.getUniqueId());
        if (plugin.getBossBarTask() != null) {
            plugin.getBossBarTask().removeBossBar(player);
        }

        boolean network = plugin.getSettingsManager().isNetworkMode();
        if (network) {
            plugin.getVelocityManager().endSync(player);
        }

        boolean disguised = disguiseManager.isDisguised(player);
        if (disguised && !network) {
            boolean keep = plugin.getSettingsManager().keepDisguiseOnRelog();
            if (keep) {
                plugin.getStorageService().save(player.getUniqueId(), disguiseManager.getDisguise(player));
            } else {
                plugin.getStorageService().delete(player.getUniqueId());
            }
        }

        PlayerProfile original = disguiseManager.getOriginalProfile(player);
        if (original != null && player.isOnline()) {
            try {
                player.setPlayerProfile(original);
            } catch (Throwable ignored) {
                // The player is leaving; nothing else to do.
            }
        }

        // Always restore any LuckPerms snapshot, even if the active map was
        // already removed by a pending undisguise. This prevents snapshots
        // from leaking for players who quit at the wrong moment.
        LuckPermsManager lp = plugin.getHookManager().getLuckPermsManager();
        if (lp != null && lp.isEnabled()) {
            lp.restoreTransientIdentity(player);
        }

        // Purge both the active entry and any captured original identity.
        disguiseManager.purge(player.getUniqueId());
        if (!disguised && !network) {
            // Clean stale local data when keep-on-relog is disabled.
            plugin.getStorageService().delete(player.getUniqueId());
        }
    }
}
