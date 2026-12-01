package dev.zm.disguise.listener;

import dev.zm.disguise.zMDisguise;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * Restores a persisted disguise after reconnecting.
 */
public class PlayerJoinListener implements Listener {

    private final zMDisguise plugin;

    public PlayerJoinListener(zMDisguise plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        var player = event.getPlayer();

        if (plugin.getSettingsManager().isNetworkMode()) {
            plugin.getVelocityManager().beginSync(player);
        } else if (plugin.getSettingsManager().keepDisguiseOnRelog()) {
            var profile = plugin.getStorageService().load(player.getUniqueId());
            if (profile != null) {
                plugin.getScheduler().runEntityTask(plugin, player,
                        () -> plugin.getDisguiseManager().applyDisguise(player, profile));
            }
        }

        if (player.hasPermission(plugin.getSettingsManager().getPermissionAdmin())) {
            dev.zm.disguise.util.UpdateChecker checker = plugin.getUpdateChecker();
            if (checker != null && checker.isUpdateAvailable()) {
                player.sendMessage(plugin.getMessageManager().get("messages.update-notify", "version",
                        checker.getLatestVersion(), "link", checker.getResourceUrl()));

                net.kyori.adventure.text.Component title = plugin.getMessageManager().get("update-title.title");
                net.kyori.adventure.text.Component subtitle = plugin.getMessageManager().get("update-title.subtitle",
                        "old_version", plugin.getDescription().getVersion(), "new_version", checker.getLatestVersion());
                player.showTitle(net.kyori.adventure.title.Title.title(title, subtitle,
                        net.kyori.adventure.title.Title.Times.times(
                                java.time.Duration.ofMillis(500),
                                java.time.Duration.ofMillis(4000),
                                java.time.Duration.ofMillis(1000))));
            }
        }
    }
}
