package dev.zm.disguise.api.event;

import dev.zm.disguise.model.DisguiseProfile;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

/**
 * Fired on the backend after a disguise has been removed and the player's real
 * profile, display name and tab list have been restored.
 */
public class PlayerUndisguiseEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final DisguiseProfile profile;
    private final String realName;

    public PlayerUndisguiseEvent(Player player, DisguiseProfile profile, String realName) {
        this.player = player;
        this.profile = profile;
        this.realName = realName;
    }

    public Player getPlayer() {
        return player;
    }

    /** @return the disguise that was removed, or null if it was already gone. */
    public DisguiseProfile getProfile() {
        return profile;
    }

    /** @return the restored real account name. */
    public String getRealName() {
        return realName;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
