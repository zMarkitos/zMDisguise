package dev.zm.disguise.task;

import dev.zm.disguise.config.MessageManager;
import dev.zm.disguise.config.SettingsManager;
import dev.zm.disguise.manager.DisguiseManager;
import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.zMDisguise;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;

public class ActionBarTask {

    private final zMDisguise plugin;
    private final DisguiseManager disguiseManager;

    public ActionBarTask(zMDisguise plugin) {
        this.plugin = plugin;
        this.disguiseManager = plugin.getDisguiseManager();
    }

    /** Called by the scheduler on each tick interval. */
    public void run() {
        SettingsManager cfg = plugin.getSettingsManager();
        if (!cfg.isActionBarEnabled()) return;

        for (Map.Entry<UUID, DisguiseProfile> entry : disguiseManager.getActiveDisguises().entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) continue;
            plugin.getScheduler().runEntityTask(plugin, player, () -> {
                if (!player.isOnline() || !disguiseManager.isDisguised(player)) return;
                String raw = MessageManager.applyPlaceholders(
                        cfg.getActionBarMessage(), player, entry.getValue());
                player.sendActionBar(MessageManager.colorizeCached(raw));
            });
        }
    }
}
