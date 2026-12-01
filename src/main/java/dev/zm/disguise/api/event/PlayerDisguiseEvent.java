package dev.zm.disguise.api.event;

import dev.zm.disguise.model.DisguiseProfile;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

/**
 * Fired on the backend after a disguise has been applied to the player's
 * profile, display name and tab list.
 *
 * <p>Other plugins can listen to this event to refresh their own caches,
 * scoreboards, nametags, NPCs or chat prefixes. The player UUID never changes;
 * only the visible profile name and skin do.</p>
 */
public class PlayerDisguiseEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final DisguiseProfile profile;
    private final String realName;

    public PlayerDisguiseEvent(Player player, DisguiseProfile profile, String realName) {
        this.player = player;
        this.profile = profile;
        this.realName = realName;
    }

    public Player getPlayer() {
        return player;
    }

    public DisguiseProfile getProfile() {
        return profile;
    }

    /** @return the real account name, even after the profile was changed. */
    public String getRealName() {
        return realName;
    }

    /** @return the fake name currently applied, or the real name if absent. */
    public String getDisguiseName() {
        return profile != null && profile.getName() != null ? profile.getName() : realName;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
