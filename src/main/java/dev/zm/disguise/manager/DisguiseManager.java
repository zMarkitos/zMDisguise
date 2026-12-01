package dev.zm.disguise.manager;

import com.destroystokyo.paper.profile.PlayerProfile;
import dev.zm.disguise.api.event.PlayerDisguiseEvent;
import dev.zm.disguise.api.event.PlayerUndisguiseEvent;
import dev.zm.disguise.config.MessageManager;
import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.model.SkinData;
import dev.zm.disguise.util.ProfileUtils;
import dev.zm.disguise.zMDisguise;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerChatTabCompleteEvent;

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Owns active disguises: the in-memory registry, apply/remove lifecycle and
 * disguise-aware name resolution.
 */
public class DisguiseManager {

    private static final Pattern VALID_NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");

    private final zMDisguise plugin;
    private final SkinManager skinManager;
    private final RefreshManager refreshManager;

    private final Map<UUID, DisguiseProfile> activeDisguises = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerProfile> originalProfiles = new ConcurrentHashMap<>();
    private final Map<UUID, Component> originalDisplayNames = new ConcurrentHashMap<>();
    private final Map<UUID, Component> originalListNames = new ConcurrentHashMap<>();
    private final Map<String, UUID> fakeNameIndex = new ConcurrentHashMap<>();
    private final Map<UUID, RestoredAlias> recentlyUndisguised = new ConcurrentHashMap<>();

    private record RestoredAlias(String fakeName, String realName) {
    }

    public DisguiseManager(zMDisguise plugin, SkinManager skinManager, RefreshManager refreshManager) {
        this.plugin = plugin;
        this.skinManager = skinManager;
        this.refreshManager = refreshManager;
    }

    public void applyDisguise(Player player, DisguiseProfile profile) {
        if (player == null || !player.isOnline() || profile == null) return;
        if (profile.getName() == null || !VALID_NAME.matcher(profile.getName()).matches()) {
            plugin.getLogger().warning("[zMDisguise] Rejected invalid disguise name: "
                    + profile.getName());
            return;
        }

        profile.setDisguisedAt(System.currentTimeMillis());
        register(player, profile);

        String skinName = profile.getSkin() != null ? profile.getSkin() : profile.getName();
        SkinData preloaded = profile.getSkinData();
        SkinData cached = skinName != null ? skinManager.getCached(skinName) : null;
        // EMPTY is a negative cache entry, not a valid skin: keep it out of the
        // initial profile and let the resolver retry.
        SkinData initialSkin = preloaded.isPresent() ? preloaded
                : cached != null && cached.isPresent() ? cached : SkinData.EMPTY;
        if (initialSkin.isPresent()) profile.setSkinData(initialSkin);

        plugin.getScheduler().runEntityTask(plugin, player,
                () -> applyProfile(player, profile, initialSkin));

        if (!preloaded.isPresent() && (cached == null || !cached.isPresent())
                && skinName != null && !skinName.isEmpty()) {
            skinManager.resolveFresh(skinName, profile.getTargetUuid()).whenComplete((skin, error) -> {
                if (error != null) {
                    plugin.getLogger().warning("[zMDisguise] Could not resolve skin for "
                            + skinName + ": " + error.getMessage());
                    return;
                }
                if (skin == null || !skin.isPresent()) return;
                plugin.getScheduler().runEntityTask(plugin, player,
                        () -> applyResolvedSkin(player, profile, skin));
            });
        }
    }

    private void applyProfile(Player player, DisguiseProfile profile, SkinData skin) {
        if (!player.isOnline()) return;
        UUID playerUuid = player.getUniqueId();
        // A newer disguise or an undisguise may have completed while the skin
        // lookup was running.
        DisguiseProfile current = activeDisguises.get(playerUuid);
        if (current == null || current != profile) return;

        String realName = realName(player);
        try {
            PlayerProfile baseProfile = originalProfiles.get(playerUuid);
            if (baseProfile == null) baseProfile = player.getPlayerProfile();
            PlayerProfile paperProfile = ProfileUtils.copy(baseProfile, playerUuid, realName);

            if (skin != null && skin.isPresent()) {
                ProfileUtils.applySkin(paperProfile, skin);
            }
            ProfileUtils.setName(paperProfile, profile.getName());
            player.setPlayerProfile(paperProfile);
        } catch (Throwable t) {
            plugin.getLogger().warning("[zMDisguise] Could not change the profile of "
                    + realName + ": " + t.getMessage());
            // Best effort: put the captured real profile back before dropping
            // the state, so a failed apply never leaves a half-changed player.
            try {
                PlayerProfile original = ProfileUtils.copy(originalProfiles.get(playerUuid));
                if (original != null) player.setPlayerProfile(original);
            } catch (Throwable ignored) {
            }
            forgetActive(playerUuid);
            finishRestore(playerUuid);
            return;
        }

        updateDisguisePresentation(player, profile);
        fireDisguiseEvent(player, profile, realName);
    }

    private void applyResolvedSkin(Player player, DisguiseProfile profile, SkinData skin) {
        if (!player.isOnline() || activeDisguises.get(player.getUniqueId()) != profile) return;
        profile.setSkinData(skin);
        try {
            PlayerProfile current = ProfileUtils.copy(player.getPlayerProfile(),
                    player.getUniqueId(), realName(player));
            ProfileUtils.applySkin(current, skin);
            player.setPlayerProfile(current);
        } catch (Throwable t) {
            plugin.getLogger().warning("[zMDisguise] Could not apply the resolved skin for "
                    + realName(player) + ": " + t.getMessage());
            return;
        }

        refreshManager.refreshPlayer(player);
        if (!profile.isProxySourced() && plugin.getSettingsManager().isNetworkMode()) {
            plugin.getVelocityManager().sendDisguise(player, profile);
        }
    }

    public void refreshDisguiseMetadata(Player player, DisguiseProfile profile) {
        if (player == null || profile == null) return;
        plugin.getScheduler().runEntityTask(plugin, player, () -> {
            if (!player.isOnline() || activeDisguises.get(player.getUniqueId()) != profile) return;
            updateDisguisePresentation(player, profile);
        });
    }

    private void updateDisguisePresentation(Player player, DisguiseProfile profile) {
        UUID playerUuid = player.getUniqueId();
        if (profile.getName() != null && !profile.getName().isEmpty()) {
            String visual = (profile.getPrefix() != null ? profile.getPrefix() : "") + profile.getName();
            player.displayName(MessageManager.colorize(visual));
            player.playerListName(MessageManager.colorize(visual));
        }

        LuckPermsManager lp = plugin.getHookManager().getLuckPermsManager();
        if (lp != null && lp.isEnabled() && plugin.getSettingsManager().applyLuckPerms()) {
            lp.applyTransientIdentity(player, profile.getTargetUuid(), profile.getGroups(),
                    profile.getPrimaryGroup(), () -> activeDisguises.get(playerUuid) == profile);
        }

        refreshManager.refreshPlayer(player);
        if (!profile.isProxySourced() && plugin.getSettingsManager().isNetworkMode()) {
            plugin.getVelocityManager().sendDisguise(player, profile);
        }
    }

    public void removeDisguise(Player player) {
        removeDisguise(player, true);
    }

    public void removeDisguise(Player player, boolean notifyProxy) {
        if (player == null) return;

        UUID playerUuid = player.getUniqueId();
        DisguiseProfile previous = activeDisguises.get(playerUuid);
        if (previous == null && !originalProfiles.containsKey(playerUuid)) return;

        PlayerProfile original = ProfileUtils.copy(originalProfiles.get(playerUuid));
        Component originalDisplay = originalDisplayNames.get(playerUuid);
        Component originalList = originalListNames.get(playerUuid);
        String realName = realName(player);

        LuckPermsManager lp = plugin.getHookManager().getLuckPermsManager();
        if (lp != null && lp.isEnabled()) {
            lp.restoreTransientIdentity(player);
        }

        // Drop the active state immediately, but keep the captured original
        // profile/display until the actual restore runs. If a new disguise is
        // applied in the meantime, it will reuse the real original instead of
        // capturing the previous fake profile.
        forgetActive(playerUuid);
        if (player.isOnline() && previous != null
                && previous.getName() != null && !previous.getName().isEmpty()) {
            recentlyUndisguised.put(playerUuid, new RestoredAlias(previous.getName(), realName));
        }

        if (!player.isOnline()) {
            finishRestore(playerUuid);
            return;
        }

        plugin.getScheduler().runEntityTask(plugin, player, () -> {
            if (!player.isOnline()) return;
            // If a new disguise was applied in the meantime, do not clobber it.
            if (isDisguised(player)) return;

            try {
                if (original != null) {
                    player.setPlayerProfile(original);
                }
                player.displayName(originalDisplay != null
                        ? originalDisplay : Component.text(realName));
                player.playerListName(originalList != null
                        ? originalList : Component.text(realName));
            } catch (Throwable t) {
                plugin.getLogger().warning("[zMDisguise] Could not restore the profile of "
                        + realName + ": " + t.getMessage());
            }

            refreshManager.refreshPlayer(player);
            player.updateCommands();
            finishRestore(playerUuid);
            fireUndisguiseEvent(player, previous, realName);
            if (notifyProxy && plugin.getSettingsManager().isNetworkMode()) {
                plugin.getVelocityManager().sendUndisguise(player);
            }
        });
    }

    public void refreshPlayer(Player player) {
        refreshManager.refreshPlayer(player);
    }

    private synchronized void register(Player player, DisguiseProfile profile) {
        UUID uuid = player.getUniqueId();
        originalProfiles.computeIfAbsent(uuid,
                k -> ProfileUtils.copy(player.getPlayerProfile(), uuid, player.getName()));
        originalDisplayNames.computeIfAbsent(uuid, k -> safeComponent(player.displayName(),
                player.getName()));
        originalListNames.computeIfAbsent(uuid, k -> safeComponent(player.playerListName(),
                player.getName()));

        DisguiseProfile previous = activeDisguises.put(uuid, profile);
        recentlyUndisguised.remove(uuid);
        if (previous != null && previous.getName() != null) {
            fakeNameIndex.remove(previous.getName().toLowerCase(Locale.ROOT), uuid);
        }
        if (profile.getName() != null) {
            fakeNameIndex.put(profile.getName().toLowerCase(Locale.ROOT), uuid);
        }
    }

    private static Component safeComponent(Component component, String fallback) {
        return component != null ? component : Component.text(fallback == null ? "" : fallback);
    }

    /** Removes active state only; the captured real identity stays until restored. */
    private synchronized void forgetActive(UUID uuid) {
        DisguiseProfile removed = activeDisguises.remove(uuid);
        if (removed != null && removed.getName() != null) {
            fakeNameIndex.remove(removed.getName().toLowerCase(Locale.ROOT), uuid);
        }
        refreshManager.forget(uuid);
    }

    /** Clears the saved real identity once the player is actually undisguised. */
    private synchronized void finishRestore(UUID uuid) {
        if (activeDisguises.containsKey(uuid)) return;
        originalProfiles.remove(uuid);
        originalDisplayNames.remove(uuid);
        originalListNames.remove(uuid);
        refreshManager.forget(uuid);
    }

    /** Real account name, even while the player's profile is disguised. */
    public String getRealName(Player player) {
        return realName(player);
    }

    private String realName(Player player) {
        if (player == null) return "";
        PlayerProfile original = originalProfiles.get(player.getUniqueId());
        if (original != null && original.getName() != null && !original.getName().isEmpty()) {
            return original.getName();
        }
        return player.getName();
    }

    private void fireDisguiseEvent(Player player, DisguiseProfile profile, String realName) {
        try {
            // Defensive copy: listeners must not mutate the live disguise state.
            Bukkit.getPluginManager().callEvent(
                    new PlayerDisguiseEvent(player, profile != null ? profile.copy() : null, realName));
        } catch (Throwable t) {
            plugin.getLogger().warning("[zMDisguise] A PlayerDisguiseEvent listener failed: " + t.getMessage());
        }
    }

    private void fireUndisguiseEvent(Player player, DisguiseProfile profile, String realName) {
        try {
            // Defensive copy: listeners must not mutate the removed disguise.
            Bukkit.getPluginManager().callEvent(
                    new PlayerUndisguiseEvent(player, profile != null ? profile.copy() : null, realName));
        } catch (Throwable t) {
            plugin.getLogger().warning("[zMDisguise] A PlayerUndisguiseEvent listener failed: " + t.getMessage());
        }
    }

    public DisguiseProfile getDisguise(Player player) {
        return player == null ? null : activeDisguises.get(player.getUniqueId());
    }

    public DisguiseProfile getDisguise(UUID uuid) {
        return uuid == null ? null : activeDisguises.get(uuid);
    }

    public PlayerProfile getOriginalProfile(Player player) {
        if (player == null) return null;
        return ProfileUtils.copy(originalProfiles.get(player.getUniqueId()));
    }

    public boolean isDisguised(Player player) {
        return player != null && activeDisguises.containsKey(player.getUniqueId());
    }

    public boolean isDisguised(UUID uuid) {
        return uuid != null && activeDisguises.containsKey(uuid);
    }

    public Optional<UUID> findUuidByFakeName(String fakeName) {
        if (fakeName == null) return Optional.empty();
        return Optional.ofNullable(fakeNameIndex.get(fakeName.toLowerCase(Locale.ROOT)));
    }

    public Map<UUID, DisguiseProfile> getActiveDisguises() {
        return Collections.unmodifiableMap(activeDisguises);
    }

    public synchronized void purge(UUID uuid) {
        if (uuid == null) return;
        recentlyUndisguised.remove(uuid);
        DisguiseProfile removed = activeDisguises.remove(uuid);
        originalProfiles.remove(uuid);
        originalDisplayNames.remove(uuid);
        originalListNames.remove(uuid);
        if (removed != null && removed.getName() != null) {
            fakeNameIndex.remove(removed.getName().toLowerCase(Locale.ROOT), uuid);
        }
        refreshManager.forget(uuid);
    }

    /**
     * Resolves a player by real account name (even while disguised) or by the
     * active disguise name.
     */
    public Player resolve(String name) {
        if (name == null || name.isEmpty()) return null;
        Player byReal = Bukkit.getPlayerExact(name);
        if (byReal != null) return byReal;

        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online.getName().equalsIgnoreCase(name)
                    || realName(online).equalsIgnoreCase(name)) {
                return online;
            }
        }
        return findByFakeName(name).orElse(null);
    }

    public Optional<Player> findByFakeName(String fakeName) {
        if (fakeName == null) return Optional.empty();
        return findUuidByFakeName(fakeName)
                .map(Bukkit::getPlayer)
                .filter(p -> p != null && p.isOnline());
    }

    public boolean isNameTaken(String fakeName, Player target) {
        if (fakeName == null) return false;
        UUID targetUuid = target != null ? target.getUniqueId() : null;

        for (Player p : Bukkit.getOnlinePlayers()) {
            if (targetUuid != null && p.getUniqueId().equals(targetUuid)) continue;
            if (p.getName().equalsIgnoreCase(fakeName)
                    || realName(p).equalsIgnoreCase(fakeName)) return true;
        }

        Optional<UUID> disguised = findUuidByFakeName(fakeName);
        return disguised.isPresent() && !disguised.get().equals(targetUuid);
    }

    public void clear() {
        activeDisguises.clear();
        originalProfiles.clear();
        originalDisplayNames.clear();
        originalListNames.clear();
        fakeNameIndex.clear();
        recentlyUndisguised.clear();
        refreshManager.clear();
    }

    public void correctRestoredTabCompletion(PlayerChatTabCompleteEvent event) {
        if (event == null || event.getPlayer() == null) return;
        RestoredAlias alias = recentlyUndisguised.get(event.getPlayer().getUniqueId());
        if (alias == null) return;
        if (!alias.fakeName().equalsIgnoreCase(alias.realName())
                && Bukkit.getPlayerExact(alias.fakeName()) != null) return;

        Collection<String> completions = event.getTabCompletions();
        boolean removedFakeName = false;
        for (Iterator<String> iterator = completions.iterator(); iterator.hasNext();) {
            String completion = iterator.next();
            if (completion != null && completion.equalsIgnoreCase(alias.fakeName())) {
                iterator.remove();
                removedFakeName = true;
            }
        }
        if (!removedFakeName) return;

        String token = event.getLastToken();
        if (alias.realName().regionMatches(true, 0, token, 0, token.length())
                && completions.stream().noneMatch(name -> name.equalsIgnoreCase(alias.realName()))) {
            completions.add(alias.realName());
        }
    }
}
