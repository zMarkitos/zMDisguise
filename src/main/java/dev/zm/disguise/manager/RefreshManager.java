package dev.zm.disguise.manager;

import dev.zm.disguise.scheduler.SchedulerAdapter;
import dev.zm.disguise.zMDisguise;
import org.bukkit.entity.Player;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Forces the minimum possible visibility refresh after a profile change.
 *
 * Only players that actually track the disguised entity are touched, so the
 * cost does not grow with the whole server population.
 */
public class RefreshManager {

    private static final long DEBOUNCE_MS = 400L;

    private final zMDisguise plugin;
    private final ConcurrentHashMap<UUID, Long> lastRefresh = new ConcurrentHashMap<>();

    public RefreshManager(zMDisguise plugin) {
        this.plugin = plugin;
    }

    public void refreshPlayer(Player player) {
        if (player == null || !player.isOnline()) return;

        long now = System.currentTimeMillis();
        Long previous = lastRefresh.put(player.getUniqueId(), now);
        if (previous != null && now - previous < DEBOUNCE_MS) return;

        final Set<Player> observers;
        try {
            observers = player.getTrackedBy();
        } catch (Throwable t) {
            return;
        }
        if (observers == null || observers.isEmpty()) return;

        SchedulerAdapter scheduler = plugin.getScheduler();
        for (Player observer : observers) {
            if (observer == null || observer.equals(player) || !observer.isOnline()) continue;
            scheduler.runEntityTask(plugin, observer, () -> {
                if (!observer.isOnline() || !player.isOnline()) return;
                if (observer.canSee(player)) {
                    observer.hidePlayer(plugin, player);
                    observer.showPlayer(plugin, player);
                }
            });
        }
    }

    /**
     * Drops the debounce entry for a player. Called when the player quits or
     * the disguise is purged so the map cannot grow with offline UUIDs.
     */
    public void forget(UUID uuid) {
        if (uuid != null) lastRefresh.remove(uuid);
    }

    public void clear() {
        lastRefresh.clear();
    }
}
