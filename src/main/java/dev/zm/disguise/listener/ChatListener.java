package dev.zm.disguise.listener;

import dev.zm.disguise.config.MessageManager;
import dev.zm.disguise.manager.DisguiseManager;
import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.zMDisguise;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChatTabCompleteEvent;

/**
 * Handles chat search input and renders the disguise name in chat.
 */
public class ChatListener implements Listener {

    private final zMDisguise plugin;
    private final DisguiseManager disguiseManager;

    public ChatListener(zMDisguise plugin) {
        this.plugin = plugin;
        this.disguiseManager = plugin.getDisguiseManager();
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInput(AsyncChatEvent event) {
        Player player = event.getPlayer();
        if (!plugin.getChatInputManager().isPending(player)) return;

        String text = PlainTextComponentSerializer.plainText().serialize(event.message());
        event.setCancelled(true);
        // Chat events are async; input handlers may open inventories/run commands.
        plugin.getScheduler().runEntityTask(plugin, player,
                () -> plugin.getChatInputManager().handle(player, text));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        if (!disguiseManager.isDisguised(player)) return;

        DisguiseProfile profile = disguiseManager.getDisguise(player);
        String nameRaw = (profile.getPrefix() != null ? profile.getPrefix() : "") + profile.getName();
        Component displayName = MessageManager.colorizeCached(nameRaw);

        event.renderer((source, sourceDisplayName, message, viewer) -> Component.text()
                .append(displayName)
                .append(Component.text(": "))
                .append(message)
                .build());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onChatTabComplete(PlayerChatTabCompleteEvent event) {
        disguiseManager.correctRestoredTabCompletion(event);
    }
}
