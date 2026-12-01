package dev.zm.disguise.gui;

import dev.zm.disguise.config.MessageManager;
import dev.zm.disguise.manager.DisguiseManager;
import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.model.SkinData;
import dev.zm.disguise.util.ProfileUtils;
import dev.zm.disguise.zMDisguise;
import com.destroystokyo.paper.profile.PlayerProfile;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * GUI that shows all currently disguised players.
 * Requires zmdisguise.admin permission.
 *
 * <p>All Bukkit objects (players, locations) are snapshotted and rendered on
 * the owning thread. The menu never touches a player from an async task, which
 * keeps it safe on Folia and avoids stale cross-thread reads.</p>
 */
public class DisguisedPlayersMenu implements Menu, Listener {

    private record Entry(UUID uuid, String realName, String fakeName, String primaryGroup,
            int extraRanks, long disguisedAt, SkinData skinData) {
    }

    private final zMDisguise plugin;
    private final Player viewer;
    private Inventory inventory;
    private boolean registered;
    private int page = 0;
    private final List<Entry> entries = new ArrayList<>();

    public DisguisedPlayersMenu(zMDisguise plugin, Player viewer) {
        this.plugin = plugin;
        this.viewer = viewer;
    }

    /** Builds a snapshot on the current thread; no async Bukkit access. */
    public void openAsync() {
        DisguiseManager manager = plugin.getDisguiseManager();
        entries.clear();
        page = 0;
        for (UUID uuid : manager.getActiveDisguises().keySet()) {
            if (uuid.equals(viewer.getUniqueId())) continue;
            Player target = Bukkit.getPlayer(uuid);
            DisguiseProfile profile = manager.getDisguise(uuid);
            if (target == null || !target.isOnline() || profile == null) continue;

            List<String> groups = profile.getGroups();
            int extra = groups != null && profile.getPrimaryGroup() != null
                    ? Math.max(0, groups.size() - 1) : 0;
            entries.add(new Entry(uuid, manager.getRealName(target), profile.getName(),
                    profile.getPrimaryGroup(), extra, profile.getDisguisedAt(), profile.getSkinData()));
        }

        if (entries.isEmpty()) {
            viewer.sendMessage(plugin.getMessageManager().get("messages.no-disguised-players"));
            return;
        }
        open(viewer);
    }

    @Override
    public Inventory getInventory() {
        dev.zm.disguise.config.SettingsManager cfg = plugin.getSettingsManager();
        Component title = MessageManager.colorize(cfg.getMenuTitle("disguised-players-menu"));
        int size = cfg.getMenuSize("disguised-players-menu");
        inventory = Bukkit.createInventory(null, size, title);
        buildPage();
        return inventory;
    }

    private void buildPage() {
        if (inventory == null) return;
        inventory.clear();
        int size = inventory.getSize();
        int perPage = Math.max(1, size - 9);
        int pages = Math.max(1, (entries.size() + perPage - 1) / perPage);
        if (page >= pages) page = pages - 1;
        if (page < 0) page = 0;

        int start = page * perPage;
        int end = Math.min(start + perPage, entries.size());
        for (int i = start; i < end; i++) {
            inventory.setItem(i - start, buildSkull(entries.get(i)));
        }

        ItemStack filler = simple(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = Math.max(0, size - 9); i < size; i++) {
            inventory.setItem(i, filler);
        }
        if (size >= 9) {
            if (page > 0) {
                inventory.setItem(size - 6, simple(Material.ARROW,
                        plugin.getMessageManager().getString("gui-items.previous")));
            }
            inventory.setItem(size - 5, simple(Material.BARRIER,
                    plugin.getMessageManager().getString("gui-items.back")));
            if (page + 1 < pages) {
                inventory.setItem(size - 4, simple(Material.ARROW,
                        plugin.getMessageManager().getString("gui-items.next")));
            }
        }
    }

    @Override
    public void open(Player player) {
        player.openInventory(getInventory());
        if (!registered) {
            Bukkit.getPluginManager().registerEvents(this, plugin);
            registered = true;
        }
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (inventory == null || !event.getInventory().equals(inventory)) return;
        if (!(event.getWhoClicked() instanceof Player clicker) || !clicker.equals(viewer)) return;
        event.setCancelled(true);

        if (event.getClickedInventory() == null || !event.getClickedInventory().equals(inventory)) return;

        int slot = event.getRawSlot();
        int size = inventory.getSize();
        int perPage = Math.max(1, size - 9);
        int pages = Math.max(1, (entries.size() + perPage - 1) / perPage);
        if (size >= 9 && slot == size - 5) {
            viewer.closeInventory();
            new MainMenu(plugin).open(viewer);
            return;
        }
        if (size >= 9 && slot == size - 6 && page > 0) {
            page--;
            buildPage();
            return;
        }
        if (size >= 9 && slot == size - 4 && page + 1 < pages) {
            page++;
            buildPage();
            return;
        }

        int index = page * perPage + slot;
        if (slot < 0 || slot >= perPage || index >= entries.size()) return;
        Entry entry = entries.get(index);
        Player target = Bukkit.getPlayer(entry.uuid());

        viewer.closeInventory();

        if (target == null || !target.isOnline()
                || !plugin.getDisguiseManager().isDisguised(target)) {
            viewer.sendMessage(plugin.getMessageManager().get("messages.player-disconnected"));
            return;
        }

        if (!viewer.hasPermission("minecraft.command.teleport")
                && !viewer.hasPermission(plugin.getSettingsManager().getPermissionAdmin())) {
            viewer.sendMessage(plugin.getMessageManager().get("messages.no-permission"));
            return;
        }

        String name = plugin.getDisguiseManager().getRealName(target);
        // Read the target location on its own region thread, then move the
        // viewer on the viewer's region thread. This is Folia-safe.
        plugin.getScheduler().runEntityTask(plugin, target, () -> {
            org.bukkit.Location destination = target.getLocation();
            plugin.getScheduler().runEntityTask(plugin, viewer, () ->
                    viewer.teleportAsync(destination).thenAccept(success ->
                            plugin.getScheduler().runEntityTask(plugin, viewer, () -> {
                                if (!viewer.isOnline()) return;
                                viewer.sendMessage(success
                                        ? plugin.getMessageManager().get("messages.teleported-to", "name", name)
                                        : plugin.getMessageManager().get("messages.operation-failed"));
                            })));
        });
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (inventory != null && event.getInventory().equals(inventory)
                && event.getPlayer().equals(viewer)) {
            if (registered) {
                HandlerList.unregisterAll(this);
                registered = false;
            }
        }
    }

    private ItemStack buildSkull(Entry entry) {
        ItemStack skull = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) skull.getItemMeta();
        if (meta == null) return skull;

        if (entry.skinData().isPresent()) {
            PlayerProfile profile = Bukkit.createProfile(entry.uuid(), entry.fakeName());
            ProfileUtils.applySkin(profile, entry.skinData());
            meta.setPlayerProfile(profile);
        }

        meta.displayName(MessageManager.colorize("&#FFD700" + entry.fakeName())
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));

        List<Component> lore = new ArrayList<>();
        lore.add(plugin.getMessageManager().get("gui-lore.real-name", "name", entry.realName())
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
        lore.add(plugin.getMessageManager().get("gui-lore.disguise", "name", entry.fakeName())
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));

        if (entry.primaryGroup() != null && !entry.primaryGroup().isEmpty()) {
            lore.add(plugin.getMessageManager().get("gui-lore.group", "group", entry.primaryGroup())
                    .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
            if (entry.extraRanks() > 0) {
                lore.add(plugin.getMessageManager()
                        .get("gui-lore.extra-ranks", "amount", String.valueOf(entry.extraRanks()))
                        .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
            }
        }
        lore.add(plugin.getMessageManager().get("gui-lore.time", "time",
                        formatElapsed(System.currentTimeMillis() - entry.disguisedAt()))
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));

        lore.add(Component.empty());
        lore.add(plugin.getMessageManager().get("gui-lore.click-teleport")
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));

        meta.lore(lore);
        skull.setItemMeta(meta);
        return skull;
    }

    private String formatElapsed(long millis) {
        long minutes = TimeUnit.MILLISECONDS.toMinutes(millis);
        long seconds = TimeUnit.MILLISECONDS.toSeconds(millis) % 60;
        if (minutes > 0) return minutes + "m " + seconds + "s";
        return seconds + "s";
    }

    private ItemStack simple(Material material, String name) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(MessageManager.colorize(name)
                    .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
            item.setItemMeta(meta);
        }
        return item;
    }
}
