package dev.zm.disguise.gui;

import dev.zm.disguise.config.MessageManager;
import dev.zm.disguise.config.SettingsManager;
import dev.zm.disguise.manager.AccountManager;
import dev.zm.disguise.manager.LuckPermsManager;
import dev.zm.disguise.manager.SkinManager;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Searchable, paginated player selector.
 *
 * Uses the async player directory, chat input search, an A-Z filter and
 * rejects names that are online or already disguised.
 */
public class PlayerSelectorMenu implements Menu, Listener {

    private record IdentityData(List<String> groups, String primaryGroup, String prefix, String suffix) {
        private IdentityData {
            groups = List.copyOf(groups);
        }
    }

    private static final int PAGE_SIZE = 45;
    private static final int SLOT_PREV = 45;
    private static final int SLOT_CLEAR = 46;
    private static final int SLOT_SEARCH = 47;
    private static final int SLOT_BACK = 49;
    private static final int SLOT_FILTER = 50;
    private static final int SLOT_NEXT = 53;

    private final zMDisguise plugin;
    private final Player viewer;
    private final List<AccountManager.PlayerEntry> all = new ArrayList<>();
    private final List<AccountManager.PlayerEntry> visible = new ArrayList<>();
    private final Set<String> skinRequests = ConcurrentHashMap.newKeySet();
    private final Map<String, SkinData> pendingSkins = new ConcurrentHashMap<>();
    private final AtomicBoolean flushScheduled = new AtomicBoolean();

    private int page = 0;
    private String query = "";
    private char letterFilter = 0;
    private Inventory inventory;
    private boolean registered;
    private volatile boolean closed;

    public PlayerSelectorMenu(zMDisguise plugin, Player viewer) {
        this.plugin = plugin;
        this.viewer = viewer;
    }

    /** Starts async directory loading and opens the menu when ready. */
    public void openAsync() {
        plugin.getAccountManager().getDirectory().thenAccept(entries ->
                // The inventory must be built/opened on the viewer's own
                // region thread; the global region scheduler is not safe for
                // this on Folia.
                plugin.getScheduler().runEntityTask(plugin, viewer, () -> {
                    if (closed || !viewer.isOnline()) return;
                    this.all.clear();
                    SettingsManager cfg = plugin.getSettingsManager();
                    for (AccountManager.PlayerEntry entry : entries) {
                        if (entry.uuid().equals(viewer.getUniqueId())) continue;
                        // Requirement: do not allow copying an identity that is
                        // currently connected (prevents duplicate names).
                        if (cfg.blockOnlineTargets() && entry.online()) continue;
                        this.all.add(entry);
                    }
                    applyFilter();
                    open(viewer);
                }));
    }

    private void applyFilter() {
        visible.clear();
        String needle = query.toLowerCase(Locale.ROOT);
        for (AccountManager.PlayerEntry entry : all) {
            String name = entry.name();
            if (name == null) continue;
            if (letterFilter != 0 && (name.isEmpty()
                    || Character.toUpperCase(name.charAt(0)) != letterFilter)) continue;
            if (!needle.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(needle)) continue;
            visible.add(entry);
        }
        int maxPage = Math.max(0, (visible.size() - 1) / PAGE_SIZE);
        if (page > maxPage) page = maxPage;
    }

    @Override
    public Inventory getInventory() {
        inventory = createInventory();
        buildPage();
        return inventory;
    }

    private Inventory createInventory() {
        SettingsManager cfg = plugin.getSettingsManager();
        Component title = MessageManager.colorize(cfg.getMenuTitle("player-selector"));
        // The selector layout uses fixed control slots 45-53.
        return Bukkit.createInventory(null, 54, title);
    }

    private void buildPage() {
        if (inventory == null) return;
        inventory.clear();
        // Everything cached is rendered again by this pass, so stale pending
        // updates from a previous page can be discarded.
        pendingSkins.clear();

        ItemStack filler = buildSimpleItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = PAGE_SIZE; i < 54; i++) inventory.setItem(i, filler);

        int start = page * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, visible.size());
        List<AccountManager.PlayerEntry> missing = new ArrayList<>(Math.max(0, end - start));
        for (int i = start; i < end; i++) {
            AccountManager.PlayerEntry entry = visible.get(i);
            int slot = i - start;
            SkinData skin = plugin.getSkinManager().getCached(entry.name());
            inventory.setItem(slot, buildSkull(entry, skin));
            // EMPTY is a short-lived negative cache entry, not a permanent
            // answer: retry it too so a transient Mojang failure can recover.
            if (skin == null || !skin.isPresent()) missing.add(entry);
        }
        requestSkins(missing);

        if (page > 0) {
            inventory.setItem(SLOT_PREV,
                    buildSimpleItem(Material.ARROW, plugin.getMessageManager().getString("gui-items.previous")));
        }
        if (end < visible.size()) {
            inventory.setItem(SLOT_NEXT,
                    buildSimpleItem(Material.ARROW, plugin.getMessageManager().getString("gui-items.next")));
        }

        inventory.setItem(SLOT_BACK, buildSimpleItem(Material.BARRIER,
                plugin.getMessageManager().getString("gui-items.back")));
        inventory.setItem(SLOT_SEARCH, buildSearchItem());
        inventory.setItem(SLOT_FILTER, buildFilterItem());
        inventory.setItem(SLOT_CLEAR, buildSimpleItem(Material.COMPASS,
                plugin.getMessageManager().getString("gui-items.clear-filters")));
    }

    private ItemStack buildSearchItem() {
        ItemStack item = new ItemStack(Material.NAME_TAG);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(plugin.getMessageManager().get("gui-items.search")
                    .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
            List<Component> lore = new ArrayList<>();
            lore.add(plugin.getMessageManager().get("gui-items.search-current", "query",
                    query.isEmpty()
                            ? plugin.getMessageManager().getString("gui-items.none")
                            : query));
            lore.add(plugin.getMessageManager().get("gui-items.search-hint"));
            lore.add(plugin.getMessageManager().get("gui-items.search-cancel"));
            meta.lore(lore);
            item.setItemMeta(meta);
        }
        return item;
    }

    private ItemStack buildFilterItem() {
        ItemStack item = new ItemStack(Material.HOPPER);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(plugin.getMessageManager().get("gui-items.filter")
                    .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
            List<Component> lore = new ArrayList<>();
            lore.add(plugin.getMessageManager().get("gui-items.filter-current", "value",
                    letterFilter == 0
                            ? plugin.getMessageManager().getString("gui-items.all")
                            : String.valueOf(letterFilter)));
            lore.add(plugin.getMessageManager().get("gui-items.filter-next"));
            lore.add(plugin.getMessageManager().get("gui-items.filter-clear"));
            meta.lore(lore);
            item.setItemMeta(meta);
        }
        return item;
    }

    private ItemStack buildSkull(AccountManager.PlayerEntry entry, SkinData skin) {
        ItemStack skull = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) skull.getItemMeta();
        if (meta == null) return skull;

        if (skin != null && skin.isPresent()) {
            PlayerProfile profile = Bukkit.createProfile(entry.uuid(), entry.name());
            ProfileUtils.applySkin(profile, skin);
            meta.setPlayerProfile(profile);
        }

        meta.displayName(MessageManager.colorize("&#FFD700" + entry.name())
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));

        List<Component> lore = new ArrayList<>();
        lore.add(plugin.getMessageManager()
                .get("gui-lore.uuid", "uuid", entry.uuid().toString().substring(0, 8) + "...")
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));

        LuckPermsManager lp = plugin.getHookManager().getLuckPermsManager();
        if (lp != null && lp.isEnabled()) {
            String group = lp.getCachedPrimaryGroup(entry.uuid());
            if (group != null && !group.isEmpty()) {
                lore.add(MessageManager.colorize(
                        plugin.getMessageManager().getRaw("gui-lore.rank", null, null) + group)
                        .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
            }
        }
        if (entry.online()) {
            lore.add(plugin.getMessageManager().get("gui-items.online-cannot-copy"));
        }
        lore.add(Component.empty());
        lore.add(plugin.getMessageManager().get("gui-lore.click-copy")
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
        meta.lore(lore);
        skull.setItemMeta(meta);
        return skull;
    }

    /**
     * Requests a whole page at once. {@link SkinManager#resolveAll} batches the
     * Mojang name lookups, while each completed skin is coalesced into a single
     * main/region-thread inventory update instead of one task per head.
     */
    private void requestSkins(List<AccountManager.PlayerEntry> entries) {
        if (entries.isEmpty() || closed) return;

        List<SkinManager.Request> requests = new ArrayList<>(entries.size());
        Map<String, AccountManager.PlayerEntry> byKey = new HashMap<>(entries.size() * 2);
        for (AccountManager.PlayerEntry entry : entries) {
            String name = entry.name();
            if (name == null || name.isEmpty()) continue;
            String key = name.trim().toLowerCase(Locale.ROOT);
            if (!skinRequests.add(key)) continue;
            requests.add(new SkinManager.Request(name, entry.uuid()));
            byKey.put(key, entry);
        }
        if (requests.isEmpty()) return;

        Map<String, CompletableFuture<SkinData>> futures =
                plugin.getSkinManager().resolveAll(requests);

        for (SkinManager.Request request : requests) {
            String key = request.name().trim().toLowerCase(Locale.ROOT);
            CompletableFuture<SkinData> future = futures.get(key);
            if (future == null) {
                skinRequests.remove(key);
                continue;
            }
            future.whenComplete((skin, error) -> {
                skinRequests.remove(key);
                if (error != null) {
                    plugin.getLogger().fine("[zMDisguise] Could not resolve skin for "
                            + request.name() + ": " + error.getMessage());
                    return;
                }
                if (skin == null || !skin.isPresent() || closed) return;
                if (byKey.get(key) == null) return;
                pendingSkins.put(key, skin);
                scheduleFlush();
            });
        }
    }

    private void scheduleFlush() {
        if (closed || !plugin.isEnabled()
                || !flushScheduled.compareAndSet(false, true)) return;
        try {
            plugin.getScheduler().runEntityTask(plugin, viewer, this::flushSkins);
        } catch (Throwable t) {
            // The viewer may have disconnected while the skin was resolving.
            flushScheduled.set(false);
        }
    }

    /** Applies every skin that arrived since the last region-thread tick. */
    private void flushSkins() {
        flushScheduled.set(false);
        if (closed || !viewer.isOnline() || inventory == null
                || viewer.getOpenInventory().getTopInventory() != inventory) {
            pendingSkins.clear();
            return;
        }
        Map<String, SkinData> batch = new HashMap<>(pendingSkins);
        pendingSkins.clear();
        if (batch.isEmpty()) return;

        int start = page * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, visible.size());
        for (int i = start; i < end; i++) {
            AccountManager.PlayerEntry entry = visible.get(i);
            SkinData skin = batch.get(entry.name().trim().toLowerCase(Locale.ROOT));
            if (skin == null || !skin.isPresent()) continue;
            inventory.setItem(i - start, buildSkull(entry, skin));
        }
    }

    @Override
    public void open(Player player) {
        // Reopening after a search/back navigation is the same menu instance.
        closed = false;
        flushScheduled.set(false);
        // Open first, then populate: a cached skin can complete synchronously
        // and its update must land on the inventory that is already visible.
        inventory = createInventory();
        player.openInventory(inventory);
        buildPage();
        if (!registered) {
            Bukkit.getPluginManager().registerEvents(this, plugin);
            registered = true;
        }
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!event.getInventory().equals(inventory)) return;
        if (!(event.getWhoClicked() instanceof Player clicker) || !clicker.equals(viewer)) return;
        event.setCancelled(true);

        if (event.getClickedInventory() == null || !event.getClickedInventory().equals(inventory)) return;

        int slot = event.getRawSlot();
        if (slot == SLOT_PREV && page > 0) {
            page--;
            buildPage();
            return;
        }
        if (slot == SLOT_NEXT && (page + 1) * PAGE_SIZE < visible.size()) {
            page++;
            buildPage();
            return;
        }
        if (slot == SLOT_BACK) {
            viewer.closeInventory();
            new MainMenu(plugin).open(viewer);
            return;
        }
        if (slot == SLOT_SEARCH) {
            plugin.getChatInputManager().request(viewer,
                    plugin.getMessageManager().get("messages.search-prompt"), text -> {
                        query = text;
                        page = 0;
                        applyFilter();
                        open(viewer);
                    });
            return;
        }
        if (slot == SLOT_FILTER) {
            if (event.isShiftClick()) {
                letterFilter = 0;
            } else if (letterFilter == 0) {
                letterFilter = 'A';
            } else if (letterFilter == 'Z') {
                letterFilter = 0;
            } else {
                letterFilter++;
            }
            page = 0;
            applyFilter();
            buildPage();
            return;
        }
        if (slot == SLOT_CLEAR) {
            query = "";
            letterFilter = 0;
            page = 0;
            applyFilter();
            buildPage();
            return;
        }

        int index = page * PAGE_SIZE + slot;
        if (index < 0 || index >= visible.size()) return;

        AccountManager.PlayerEntry entry = visible.get(index);
        if (plugin.getSettingsManager().blockOnlineTargets() && plugin.getAccountManager().isOnline(entry.name())
                && !entry.name().equalsIgnoreCase(viewer.getName())) {
            viewer.sendMessage(plugin.getMessageManager().get("messages.online-target", "name", entry.name()));
            return;
        }
        if (plugin.getDisguiseManager().isNameTaken(entry.name(), viewer)) {
            viewer.sendMessage(plugin.getMessageManager().get("messages.name-taken", "name", entry.name()));
            return;
        }

        viewer.closeInventory();
        copyPlayerIdentity(entry);
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (inventory != null && event.getInventory().equals(inventory)
                && event.getPlayer().equals(viewer)) {
            closed = true;
            pendingSkins.clear();
            skinRequests.clear();
            flushScheduled.set(false);
            if (registered) {
                HandlerList.unregisterAll(this);
                registered = false;
            }
        }
    }

    private void copyPlayerIdentity(AccountManager.PlayerEntry target) {
        DisguiseProfile profile = new DisguiseProfile(viewer.getUniqueId());
        profile.setName(target.name());
        profile.setSkin(target.name());
        profile.setTargetUuid(target.uuid());
        // Reuse the texture the GUI already loaded so applying a disguise does
        // not start a second Mojang lookup.
        SkinData cachedSkin = plugin.getSkinManager().getCached(target.name());
        if (cachedSkin != null && cachedSkin.isPresent()) profile.setSkinData(cachedSkin);

        LuckPermsManager lp = plugin.getHookManager().getLuckPermsManager();
        CompletableFuture<IdentityData> identityFuture;
        if (lp != null && lp.isEnabled() && plugin.getSettingsManager().applyLuckPerms()) {
            identityFuture = lp.getAllGroupsAsync(target.uuid())
                    .thenCombine(lp.getPrimaryGroupAsync(target.uuid()), (groups, primary) -> {
                        String group = primary != null ? primary : "";
                        return new IdentityData(groups != null ? groups : List.of(), group,
                                group.isEmpty() ? "" : lp.getPrefix(group),
                                group.isEmpty() ? "" : lp.getSuffix(group));
                    });
        } else {
            identityFuture = CompletableFuture.completedFuture(null);
        }

        plugin.getDisguiseManager().applyDisguise(viewer, profile);
        viewer.sendMessage(plugin.getMessageManager().get(
                "messages.copied-player", "name", target.name()));
        notifyAdmins(target.name());

        identityFuture.thenAccept(identity -> {
            if (identity == null) return;
            plugin.getScheduler().runEntityTask(plugin, viewer, () -> {
                if (!viewer.isOnline()
                        || plugin.getDisguiseManager().getDisguise(viewer) != profile) return;
                profile.setGroups(identity.groups());
                profile.setPrimaryGroup(identity.primaryGroup());
                profile.setPrefix(identity.prefix());
                profile.setSuffix(identity.suffix());
                plugin.getDisguiseManager().refreshDisguiseMetadata(viewer, profile);
            });
        }).exceptionally(error -> {
            plugin.getLogger().warning("[zMDisguise] Could not resolve LuckPerms identity for "
                    + target.name() + ": " + error.getMessage());
            return null;
        });
    }

    private void notifyAdmins(String targetName) {
        if (!plugin.getSettingsManager().notifyAdmins()) return;
        String perm = plugin.getSettingsManager().getPermissionNotify();
        Component notify = plugin.getMessageManager().get(
                "messages.admin-notify", "real_name",
                plugin.getDisguiseManager().getRealName(viewer), "name", targetName);
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.hasPermission(perm)) p.sendMessage(notify);
        }
    }

    private ItemStack buildSimpleItem(Material material, String name) {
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
