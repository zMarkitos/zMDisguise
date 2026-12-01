package dev.zm.disguise.manager;

import dev.zm.disguise.zMDisguise;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Chat-based text input for GUI search fields.
 *
 * Only one pending request per player is kept. Entries are removed on quit
 * and when the plugin is disabled, so there is no reference leak.
 */
public final class ChatInputManager {

    private final zMDisguise plugin;
    private final Map<UUID, Consumer<String>> pending = new ConcurrentHashMap<>();

    public ChatInputManager(zMDisguise plugin) {
        this.plugin = plugin;
    }

    public void request(Player player, Component prompt, Consumer<String> consumer) {
        if (player == null || consumer == null) return;
        pending.put(player.getUniqueId(), consumer);
        player.closeInventory();
        player.sendMessage(prompt);
    }

    public boolean isPending(Player player) {
        return player != null && pending.containsKey(player.getUniqueId());
    }

    /** @return true if the message was consumed by a pending input. */
    public boolean handle(Player player, String message) {
        if (player == null) return false;
        Consumer<String> consumer = pending.remove(player.getUniqueId());
        if (consumer == null) return false;

        String value = message == null ? "" : message.trim();
        if (value.equalsIgnoreCase("cancel") || value.equalsIgnoreCase("cancelar")) {
            player.sendMessage(plugin.getMessageManager().get("messages.input-cancelled"));
            return true;
        }
        consumer.accept(value);
        return true;
    }

    public void cancel(Player player) {
        if (player != null) pending.remove(player.getUniqueId());
    }

    public void clear() {
        pending.clear();
    }
}
