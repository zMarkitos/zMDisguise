package dev.zm.disguise.gui;

import dev.zm.disguise.config.MessageManager;
import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.zMDisguise;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Menu that shows the user's saved disguises.
 */
public class SavedDisguisesMenu implements Menu, Listener {

    private final zMDisguise plugin;
    private final Player viewer;
    private Inventory inventory;
    private final List<String> savedNames = new ArrayList<>();
    private Map<String, DisguiseProfile> savedProfiles = new HashMap<>();
    private boolean registered;
    private int page = 0;

    public SavedDisguisesMenu(zMDisguise plugin, Player viewer) {
        this.plugin = plugin;
        this.viewer = viewer;
    }

    public void openAsync() {
        UUID uuid = viewer.getUniqueId();
        plugin.getScheduler().runTaskAsync(plugin, () -> {
            Map<String, DisguiseProfile> loaded = plugin.getStorageService().getSavedProfiles(uuid);
            // Inventory work belongs to the viewer's region thread on Folia.
            plugin.getScheduler().runEntityTask(plugin, viewer, () -> {
                if (!viewer.isOnline()) return;
                savedProfiles = loaded;
                savedNames.clear();
                savedNames.addAll(loaded.keySet());
                java.util.Collections.sort(savedNames);
                page = 0;
                open(viewer);
            });
        });
    }

    @Override
    public Inventory getInventory() {
        dev.zm.disguise.config.SettingsManager cfg = plugin.getSettingsManager();
        Component title = MessageManager.colorize(cfg.getMenuTitle("saved-disguises-selector"));
        int size = cfg.getMenuSize("saved-disguises-selector");
        inventory = Bukkit.createInventory(null, size, title);
        buildPage();
        return inventory;
    }

    private int itemsPerPage() {
        return Math.max(1, inventory.getSize() - 9);
    }

    private int totalPages() {
        int perPage = itemsPerPage();
        return Math.max(1, (savedNames.size() + perPage - 1) / perPage);
    }

    private void buildPage() {
        if (inventory == null) return;
        inventory.clear();

        int size = inventory.getSize();
        int perPage = itemsPerPage();
        int pages = totalPages();
        if (page >= pages) page = pages - 1;
        if (page < 0) page = 0;

        int start = page * perPage;
        int end = Math.min(start + perPage, savedNames.size());
        for (int i = start; i < end; i++) {
            String saveName = savedNames.get(i);
            DisguiseProfile profile = savedProfiles.get(saveName);
            if (profile == null) continue;

            ItemStack item = new ItemStack(Material.NAME_TAG);
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                meta.displayName(MessageManager.colorize("&#FFD700" + saveName)
                        .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
                List<Component> lore = new ArrayList<>();
                lore.add(plugin.getMessageManager().get("gui-lore.name", "name",
                                profile.getName() != null ? profile.getName() : saveName)
                        .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
                if (profile.getPrimaryGroup() != null && !profile.getPrimaryGroup().isEmpty()) {
                    lore.add(MessageManager
                            .colorize(plugin.getMessageManager().getRaw("gui-lore.rank", null, null) + "&#FFFFFF"
                                    + profile.getPrimaryGroup())
                            .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
                }
                lore.add(Component.empty());
                lore.add(plugin.getMessageManager().get("gui-lore.click-equip")
                        .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
                lore.add(plugin.getMessageManager().get("gui-lore.click-delete")
                        .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
                meta.lore(lore);
                item.setItemMeta(meta);
            }
            inventory.setItem(i - start, item);
        }

        ItemStack filler = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta fillerMeta = filler.getItemMeta();
        if (fillerMeta != null) {
            fillerMeta.displayName(Component.empty());
            filler.setItemMeta(fillerMeta);
        }
        for (int i = Math.max(0, size - 9); i < size; i++) {
            inventory.setItem(i, filler);
        }

        if (size >= 9) {
            if (page > 0) {
                inventory.setItem(size - 6, buildControl(Material.ARROW,
                        plugin.getMessageManager().getString("gui-items.previous")));
            }
            inventory.setItem(size - 5, buildControl(Material.BARRIER,
                    plugin.getMessageManager().getString("gui-items.back")));
            if (page + 1 < pages) {
                inventory.setItem(size - 4, buildControl(Material.ARROW,
                        plugin.getMessageManager().getString("gui-items.next")));
            }
        }
    }

    private ItemStack buildControl(Material material, String name) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(MessageManager.colorize(name)
                    .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
            item.setItemMeta(meta);
        }
        return item;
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
        if (!(event.getWhoClicked() instanceof Player) || !event.getWhoClicked().equals(viewer)) return;
        event.setCancelled(true);

        if (event.getClickedInventory() == null || !event.getClickedInventory().equals(inventory)) return;

        int slot = event.getRawSlot();
        int size = inventory.getSize();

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
        if (size >= 9 && slot == size - 4 && page + 1 < totalPages()) {
            page++;
            buildPage();
            return;
        }

        int index = page * itemsPerPage() + slot;
        if (slot < 0 || slot >= itemsPerPage() || index >= savedNames.size()) return;
        String saveName = savedNames.get(index);

        if (event.getClick() == ClickType.DROP) {
            savedNames.remove(index);
            savedProfiles.remove(saveName);
            buildPage();
            UUID uuid = viewer.getUniqueId();
            plugin.getScheduler().runTaskAsync(plugin,
                    () -> plugin.getStorageService().deleteSavedProfile(uuid, saveName));
            return;
        }

        DisguiseProfile profile = savedProfiles.get(saveName);
        if (profile == null) return;

        viewer.closeInventory();
        plugin.getDisguiseManager().applyDisguise(viewer, profile.copy());
        viewer.sendMessage(plugin.getMessageManager().get(
                "messages.disguised-success", "name", profile.getName() != null ? profile.getName() : "",
                "prefix", profile.getPrefix() != null ? profile.getPrefix() : ""));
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
}
