package dev.zm.disguise.manager;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.types.InheritanceNode;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Copies the target's direct LuckPerms nodes into the player's transient data
 * and restores the previous snapshot on undisguise. Persistent data is never
 * modified and all lookups are asynchronous.
 */
public class LuckPermsManager {

    private static final class Snapshot {
        final List<Node> transientNodes;

        Snapshot(Collection<Node> nodes) {
            this.transientNodes = new ArrayList<>(nodes);
        }
    }

    private boolean enabled;
    private LuckPerms api;
    private final Map<UUID, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<UUID, Long> generations = new ConcurrentHashMap<>();
    private final Object mutationLock = new Object();

    public void register() {
        try {
            api = LuckPermsProvider.get();
            enabled = api != null;
        } catch (Throwable e) {
            enabled = false;
            api = null;
        }
    }

    public boolean isEnabled() {
        return enabled && api != null;
    }

    public String getPrimaryGroup(Player player) {
        if (!isEnabled()) return "";
        User user = api.getUserManager().getUser(player.getUniqueId());
        return user != null ? user.getPrimaryGroup() : "";
    }

    /** Non-blocking cached lookup suitable for GUI code. */
    public String getCachedPrimaryGroup(UUID uuid) {
        if (!isEnabled() || uuid == null) return "";
        User user = api.getUserManager().getUser(uuid);
        return user != null ? user.getPrimaryGroup() : "";
    }

    public CompletableFuture<String> getPrimaryGroupAsync(UUID uuid) {
        if (!isEnabled()) return CompletableFuture.completedFuture("");
        User loaded = api.getUserManager().getUser(uuid);
        if (loaded != null) return CompletableFuture.completedFuture(loaded.getPrimaryGroup());
        return api.getUserManager().loadUser(uuid)
                .thenApply(user -> user != null ? user.getPrimaryGroup() : "");
    }

    /** Direct (non-inherited) groups of a user. */
    public CompletableFuture<List<String>> getAllGroupsAsync(UUID uuid) {
        if (!isEnabled()) return CompletableFuture.completedFuture(Collections.emptyList());
        return api.getUserManager().loadUser(uuid).thenApply(user -> {
            if (user == null) return Collections.emptyList();
            List<String> groups = new ArrayList<>();
            for (InheritanceNode node : user.getNodes(NodeType.INHERITANCE)) {
                groups.add(node.getGroupName());
            }
            return groups;
        });
    }

    public Collection<Group> getAllGroups() {
        if (!isEnabled()) return Collections.emptyList();
        return api.getGroupManager().getLoadedGroups();
    }

    /**
     * Applies the target identity as transient nodes. If {@code targetUuid} is
     * known the target's direct nodes are copied; otherwise fallback groups are
     * used (useful for saved disguises).
     *
     * <p>A generation token makes concurrent apply/restore calls safe: an old
     * asynchronous lookup can never overwrite a newer disguise or an
     * undisguise that completed first.</p>
     */
    public CompletableFuture<Void> applyTransientIdentity(Player player, UUID targetUuid,
            List<String> fallbackGroups, String fallbackPrimaryGroup,
            java.util.function.BooleanSupplier stillActive) {
        if (!isEnabled() || player == null) return CompletableFuture.completedFuture(null);

        UUID playerUuid = player.getUniqueId();
        long token = nextGeneration(playerUuid);
        CompletableFuture<User> selfFuture = loadUser(playerUuid);
        CompletableFuture<User> targetFuture = targetUuid != null
                ? loadUser(targetUuid)
                : CompletableFuture.completedFuture(null);

        return selfFuture.thenCombine(targetFuture, (self, target) -> {
            if (self == null) return null;
            synchronized (mutationLock) {
                if (!Objects.equals(generations.get(playerUuid), token)) return null;
                if (stillActive != null && !stillActive.getAsBoolean()) return null;
                Snapshot snapshot = snapshots.get(playerUuid);
                if (snapshot == null) {
                    snapshot = new Snapshot(self.transientData().toCollection());
                    snapshots.put(playerUuid, snapshot);
                }

                // Replace all transient nodes while disguised. The snapshot
                // guarantees an exact restore later, including nodes set by
                // other plugins before the disguise.
                self.transientData().clear();

                if (target != null) {
                    for (Node node : target.data().toCollection()) {
                        if (!node.hasExpired()) self.transientData().add(node);
                    }
                }
                if (fallbackGroups != null) {
                    for (String group : fallbackGroups) {
                        if (group != null && !group.isEmpty()) {
                            self.transientData().add(InheritanceNode.builder(group).build());
                        }
                    }
                }
                if (fallbackPrimaryGroup != null && !fallbackPrimaryGroup.isEmpty()) {
                    self.transientData().add(InheritanceNode.builder(fallbackPrimaryGroup).build());
                }

                self.getCachedData().invalidate();
            }
            return (Void) null;
        }).exceptionally(t -> null);
    }

    /**
     * Restores the exact transient data snapshot captured on the first
     * disguise. Does nothing if no snapshot exists (e.g. disguise created by an
     * older plugin version).
     */
    public CompletableFuture<Void> restoreTransientIdentity(Player player) {
        if (!isEnabled() || player == null) return CompletableFuture.completedFuture(null);
        UUID uuid = player.getUniqueId();

        Snapshot snapshot = snapshots.get(uuid);
        if (snapshot == null) {
            // Do not touch the generation here: a new disguise may have just
            // started and its async apply still needs its token to be valid.
            return CompletableFuture.completedFuture(null);
        }

        long token = nextGeneration(uuid);
        return loadUser(uuid).thenAccept(user -> {
            if (user == null) return;
            synchronized (mutationLock) {
                // A newer disguise started while the user was loading; leave
                // the snapshot in place for that disguise.
                if (!Objects.equals(generations.get(uuid), token)) return;

                Snapshot current = snapshots.get(uuid);
                if (current == null) return;

                user.transientData().clear();
                for (Node node : current.transientNodes) {
                    user.transientData().add(node);
                }
                user.getCachedData().invalidate();
                snapshots.remove(uuid, current);
                generations.remove(uuid, token);
            }
        }).exceptionally(t -> null);
    }

    /**
     * Drops a player's snapshot without touching LuckPerms. Used on hard
     * shutdown after the user has already disconnected.
     */
    public void discardSnapshot(UUID uuid) {
        if (uuid == null) return;
        synchronized (mutationLock) {
            snapshots.remove(uuid);
            generations.remove(uuid);
        }
    }

    public String getPrefix(String groupName) {
        if (!isEnabled() || groupName == null) return "";
        Group group = api.getGroupManager().getGroup(groupName);
        if (group == null) return "";
        String prefix = group.getCachedData().getMetaData().getPrefix();
        return prefix != null ? prefix : "";
    }

    public String getSuffix(String groupName) {
        if (!isEnabled() || groupName == null) return "";
        Group group = api.getGroupManager().getGroup(groupName);
        if (group == null) return "";
        String suffix = group.getCachedData().getMetaData().getSuffix();
        return suffix != null ? suffix : "";
    }

    private long nextGeneration(UUID uuid) {
        return generations.merge(uuid, 1L, Long::sum);
    }

    private CompletableFuture<User> loadUser(UUID uuid) {
        if (!isEnabled() || uuid == null) return CompletableFuture.completedFuture(null);
        User loaded = api.getUserManager().getUser(uuid);
        if (loaded != null) return CompletableFuture.completedFuture(loaded);
        return api.getUserManager().loadUser(uuid).exceptionally(t -> null);
    }
}
