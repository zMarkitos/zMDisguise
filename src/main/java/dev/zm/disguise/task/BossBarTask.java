package dev.zm.disguise.task;

import dev.zm.disguise.config.MessageManager;
import dev.zm.disguise.config.SettingsManager;
import dev.zm.disguise.manager.DisguiseManager;
import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.zMDisguise;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class BossBarTask {

    private final zMDisguise plugin;
    private final DisguiseManager disguiseManager;
    private final Map<UUID, BossBar> activeBossBars = new ConcurrentHashMap<>();

    public BossBarTask(zMDisguise plugin) {
        this.plugin = plugin;
        this.disguiseManager = plugin.getDisguiseManager();
    }

    /** Called by the scheduler on each tick interval. */
    public void run() {
        SettingsManager cfg = plugin.getSettingsManager();
        if (!cfg.isBossBarEnabled()) {
            if (!activeBossBars.isEmpty()) {
                for (UUID uuid : activeBossBars.keySet()) {
                    Player player = Bukkit.getPlayer(uuid);
                    if (player != null) {
                        plugin.getScheduler().runEntityTask(plugin, player,
                                () -> removeBossBar(player));
                    } else {
                        activeBossBars.remove(uuid);
                    }
                }
            }
            return;
        }

        // Only iterate actual disguises instead of every online player.
        for (Map.Entry<UUID, DisguiseProfile> entry : disguiseManager.getActiveDisguises().entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) {
                activeBossBars.remove(entry.getKey());
                continue;
            }
            // Player packets are region-owned on Folia.
            plugin.getScheduler().runEntityTask(plugin, player,
                    () -> {
                        if (!player.isOnline() || !disguiseManager.isDisguised(player)) {
                            removeBossBar(player);
                            return;
                        }
                        updateBossBar(player, entry.getValue(), cfg);
                    });
        }

        // Drop bars for players that undisguised since the last run.
        for (UUID uuid : activeBossBars.keySet()) {
            if (!disguiseManager.isDisguised(uuid)) {
                Player player = Bukkit.getPlayer(uuid);
                if (player != null) {
                    plugin.getScheduler().runEntityTask(plugin, player, () -> removeBossBar(player));
                } else {
                    activeBossBars.remove(uuid);
                }
            }
        }
    }

    private void updateBossBar(Player player, DisguiseProfile profile, SettingsManager cfg) {
        String rawTitle = MessageManager.applyPlaceholders(cfg.getBossBarTitle(), player, profile);
        Component title = MessageManager.colorizeCached(rawTitle);

        BossBar.Color color;
        try {
            color = BossBar.Color.valueOf(cfg.getBossBarColor().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            color = BossBar.Color.YELLOW;
        }

        BossBar.Overlay overlay = parseOverlay(cfg.getBossBarStyle());
        float progress = (float) Math.max(0.0, Math.min(1.0, cfg.getBossBarProgress()));

        UUID uuid = player.getUniqueId();
        BossBar existing = activeBossBars.get(uuid);
        if (existing != null) {
            existing.name(title);
            existing.color(color);
            existing.overlay(overlay);
            existing.progress(progress);
        } else {
            BossBar bossBar = BossBar.bossBar(title, progress, color, overlay);
            player.showBossBar(bossBar);
            activeBossBars.put(uuid, bossBar);
        }
    }

    public void removeBossBar(Player player) {
        if (player == null) return;
        BossBar bossBar = activeBossBars.remove(player.getUniqueId());
        if (bossBar != null) {
            player.hideBossBar(bossBar);
        }
    }

    /**
     * Config values historically used Bukkit-style names (SOLID,
     * SEGMENTED_*) while Adventure calls the same overlays PROGRESS and
     * NOTCHED_*. Accept both so a valid config never silently falls back.
     */
    private static BossBar.Overlay parseOverlay(String raw) {
        if (raw == null || raw.isBlank()) return BossBar.Overlay.PROGRESS;
        String value = raw.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (value) {
            case "SOLID", "PROGRESS" -> BossBar.Overlay.PROGRESS;
            case "SEGMENTED_6", "NOTCHED_6" -> BossBar.Overlay.NOTCHED_6;
            case "SEGMENTED_10", "NOTCHED_10" -> BossBar.Overlay.NOTCHED_10;
            case "SEGMENTED_12", "NOTCHED_12" -> BossBar.Overlay.NOTCHED_12;
            case "SEGMENTED_20", "NOTCHED_20" -> BossBar.Overlay.NOTCHED_20;
            default -> BossBar.Overlay.PROGRESS;
        };
    }

    public void clear() {
        for (Map.Entry<UUID, BossBar> entry : activeBossBars.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null) player.hideBossBar(entry.getValue());
        }
        activeBossBars.clear();
    }
}
