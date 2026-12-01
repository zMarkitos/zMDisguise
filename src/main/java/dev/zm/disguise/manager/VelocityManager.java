package dev.zm.disguise.manager;

import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.model.SkinData;
import dev.zm.disguise.scheduler.SchedulerAdapter;
import dev.zm.disguise.zMDisguise;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Backend ↔ proxy bridge.
 *
 * <p>The proxy owns the active disguise state. In network mode the backend
 * never reads its local storage: it sends PRESENT + SYNC_REQUEST on join and
 * applies only the proxy's DISGUISE or clears on NO_STATE. The GUI, commands
 * and all player-facing features stay on the backend.</p>
 */
public class VelocityManager implements PluginMessageListener {

    public static final String CHANNEL = "zmdisguise:main";

    public static final String SUB_DISGUISE = "DISGUISE";
    public static final String SUB_UNDISGUISE = "UNDISGUISE";
    public static final String SUB_SYNC_REQUEST = "SYNC_REQUEST";
    public static final String SUB_PRESENT = "PRESENT";
    public static final String SUB_NO_STATE = "NO_STATE";
    public static final String SUB_PING = "PING";
    public static final String SUB_CONTROL_KEY = "CONTROL_KEY";
    public static final String SUB_RELOAD_CONFIG = "RELOAD_CONFIG";
    public static final String SUB_RELOAD_RESULT = "RELOAD_RESULT";
    public static final String SUB_WHOIS_REQUEST = "WHOIS_REQUEST";

    private static final int MAX_PAYLOAD = 1_048_576;
    private final String proxyControlToken = UUID.randomUUID().toString() + UUID.randomUUID();

    private final zMDisguise plugin;
    private final Logger log;
    private final Map<UUID, Boolean> syncReceived = new ConcurrentHashMap<>();
    private final Map<UUID, Long> localChangeAt = new ConcurrentHashMap<>();
    private final Map<UUID, PendingNonce> pendingNonces = new ConcurrentHashMap<>();
    private SchedulerAdapter.TaskHandle heartbeatHandle;
    private volatile boolean networkModeActive;
    private int heartbeatIntervalSeconds;

    private record PendingNonce(String value, long at) {
    }

    public VelocityManager(zMDisguise plugin) {
        this.plugin = plugin;
        this.log = plugin.getLogger();
    }

    public void register() {
        try {
            plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
            plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL, this);
            log.info("[VelocityManager] Registered channel " + CHANNEL);
        } catch (Throwable t) {
            log.warning("[VelocityManager] Could not register channel: " + t.getMessage());
            return;
        }

        networkModeActive = plugin.getSettingsManager().isNetworkMode();
        if (networkModeActive) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                beginSync(player);
            }
            startHeartbeat();
        }
    }

    public void reloadSettings() {
        boolean enabled = plugin.getSettingsManager().isNetworkMode();
        if (enabled != networkModeActive) {
            networkModeActive = enabled;
            if (enabled) {
                for (Player player : Bukkit.getOnlinePlayers()) beginSync(player);
                startHeartbeat();
            } else {
                if (heartbeatHandle != null) heartbeatHandle.cancel();
                heartbeatHandle = null;
                syncReceived.clear();
                localChangeAt.clear();
                pendingNonces.clear();
            }
            return;
        }

        if (enabled && heartbeatIntervalSeconds != plugin.getSettingsManager().getNetworkHeartbeatSeconds()) {
            startHeartbeat();
        }
    }

    private void startHeartbeat() {
        if (heartbeatHandle != null) heartbeatHandle.cancel();
        heartbeatIntervalSeconds = plugin.getSettingsManager().getNetworkHeartbeatSeconds();
        long interval = heartbeatIntervalSeconds * 20L;
        heartbeatHandle = plugin.getScheduler().runTaskTimer(plugin, this::heartbeat, interval, interval);
    }

    public void unregister() {
        if (heartbeatHandle != null) heartbeatHandle.cancel();
        networkModeActive = false;
        syncReceived.clear();
        localChangeAt.clear();
        pendingNonces.clear();
        try {
            plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, CHANNEL);
            plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, CHANNEL, this);
        } catch (Throwable ignored) {
        }
    }

    /** Starts the proxy sync handshake for a joining player. */
    public void beginSync(Player player) {
        if (player == null) return;
        localChangeAt.remove(player.getUniqueId());
        pendingNonces.remove(player.getUniqueId());
        syncReceived.put(player.getUniqueId(), false);
        sendPresent(player);
        requestSync(player);

        long delay = Math.max(1, plugin.getSettingsManager().getNetworkSyncTimeoutMs() / 50L);
        plugin.getScheduler().runEntityTaskLater(plugin, player, () -> {
            if (!networkModeActive || !player.isOnline()) return;
            if (Boolean.TRUE.equals(syncReceived.remove(player.getUniqueId()))) return;
            if (recentLocalChange(player.getUniqueId())) return;
            pendingNonces.remove(player.getUniqueId());
            plugin.getDisguiseManager().removeDisguise(player, false);
            log.warning("[VelocityManager] No proxy SYNC response for " + player.getName()
                    + "; continuing with no disguise.");
        }, delay);
    }

    public void endSync(Player player) {
        if (player != null) {
            syncReceived.remove(player.getUniqueId());
            localChangeAt.remove(player.getUniqueId());
            pendingNonces.remove(player.getUniqueId());
        }
    }

    public void sendDisguise(Player player, DisguiseProfile profile) {
        if (player == null || profile == null) return;
        try {
            player.sendPluginMessage(plugin, CHANNEL, encodeDisguise(player, profile));
            localChangeAt.put(player.getUniqueId(), System.currentTimeMillis());
        } catch (Throwable t) {
            log.fine("[VelocityManager] sendDisguise failed: " + t.getMessage());
        }
    }

    public void sendUndisguise(Player player) {
        if (player == null) return;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF(SUB_UNDISGUISE);
                out.writeUTF(player.getUniqueId().toString());
                out.writeUTF(identityName(player));
            }
            player.sendPluginMessage(plugin, CHANNEL, bos.toByteArray());
            localChangeAt.put(player.getUniqueId(), System.currentTimeMillis());
        } catch (Throwable t) {
            log.fine("[VelocityManager] sendUndisguise failed: " + t.getMessage());
        }
    }

    public void sendPresent(Player player) {
        if (player == null) return;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF(SUB_PRESENT);
                out.writeUTF(player.getUniqueId().toString());
                out.writeUTF(identityName(player));
            }
            player.sendPluginMessage(plugin, CHANNEL, bos.toByteArray());
        } catch (Throwable ignored) {
        }
    }

    /** Asks the proxy to replay the player's disguise. */
    public void requestSync(Player player) {
        if (player == null) return;
        String nonce = UUID.randomUUID().toString();
        pendingNonces.put(player.getUniqueId(), new PendingNonce(nonce, System.currentTimeMillis()));
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF(SUB_SYNC_REQUEST);
                out.writeUTF(player.getUniqueId().toString());
                out.writeUTF(nonce);
            }
            player.sendPluginMessage(plugin, CHANNEL, bos.toByteArray());
        } catch (Throwable ignored) {
        }
    }

    private void heartbeat() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            sendPresent(player);
        }
    }

    private String identityName(Player player) {
        try {
            return plugin.getDisguiseManager().getRealName(player);
        } catch (Throwable ignored) {
            return player.getName();
        }
    }

    private byte[] encodeDisguise(Player player, DisguiseProfile profile) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(512);
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.writeUTF(SUB_DISGUISE);
            out.writeUTF(player.getUniqueId().toString());
            out.writeUTF(identityName(player));
            out.writeUTF(profile.getName() != null ? profile.getName() : player.getName());
            out.writeUTF(profile.getTargetUuid() != null ? profile.getTargetUuid().toString() : "");
            out.writeUTF(profile.getPrefix() != null ? profile.getPrefix() : "");
            out.writeUTF(profile.getSuffix() != null ? profile.getSuffix() : "");
            out.writeUTF(profile.getPrimaryGroup() != null ? profile.getPrimaryGroup() : "");

            SkinData skin = profile.getSkinData();
            out.writeUTF(skin.getValue());
            out.writeUTF(skin.getSignature());

            List<String> groups = profile.getGroups();
            out.writeInt(groups != null ? groups.size() : 0);
            if (groups != null) {
                for (String group : groups) {
                    out.writeUTF(group != null ? group : "");
                }
            }
        }
        return bos.toByteArray();
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        // Standalone servers have no proxy; never trust client-originated
        // plugin messages there.
        if (!CHANNEL.equals(channel) || player == null || message == null
                || message.length > MAX_PAYLOAD) return;

        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(message))) {
            String type = in.readUTF();
            if (SUB_RELOAD_CONFIG.equals(type)) {
                UUID claimed = parseUuid(in.readUTF());
                String token = in.readUTF();
                boolean consoleRequest = in.readBoolean();
                if (!player.getUniqueId().equals(claimed) || !isValidProxyToken(token)) return;
                handleProxyReload(player, consoleRequest);
                return;
            }
            if (SUB_WHOIS_REQUEST.equals(type)) {
                UUID claimed = parseUuid(in.readUTF());
                String token = in.readUTF();
                String fakeName = in.readUTF();
                if (!player.getUniqueId().equals(claimed) || !isValidProxyToken(token)) return;
                plugin.getScheduler().runEntityTask(plugin, player, () -> {
                    if (!player.isOnline()) return;
                    if (!player.hasPermission(plugin.getSettingsManager().getPermissionAdmin())) {
                        player.sendMessage(plugin.getMessageManager().get("messages.no-permission"));
                        return;
                    }
                    Player disguised = plugin.getDisguiseManager().findByFakeName(fakeName).orElse(null);
                    if (disguised == null) {
                        player.sendMessage(plugin.getMessageManager().get(
                                "messages.whois-not-found", "name", fakeName));
                        return;
                    }
                    player.sendMessage(plugin.getMessageManager().get("messages.whois-found",
                            "name", fakeName,
                            "real_name", plugin.getDisguiseManager().getRealName(disguised)));
                });
                return;
            }

            if (SUB_PING.equals(type)) {
                UUID claimed = parseUuid(in.readUTF());
                in.readUTF();
                if (!player.getUniqueId().equals(claimed)) return;
                announceProxyControl(player);
                if (!networkModeActive) return;
                plugin.getScheduler().runEntityTask(plugin, player, () -> {
                    sendPresent(player);
                    requestSync(player);
                });
                return;
            }
            if (!networkModeActive) return;

            if (SUB_DISGUISE.equals(type)) {
                UUID targetUuid = parseUuid(in.readUTF());
                in.readUTF();
                if (targetUuid == null || !targetUuid.equals(player.getUniqueId())) return;
                Player target = Bukkit.getPlayer(targetUuid);
                if (target == null || !target.isOnline()) return;
                DisguiseProfile profile = decodeDisguise(in, target);
                if (!acceptNonce(targetUuid, readOptionalUtf(in))) return;
                syncReceived.put(targetUuid, true);
                announceProxyControl(player);
                if (recentLocalChange(targetUuid)) return;
                profile.setProxySourced(true);
                plugin.getScheduler().runEntityTask(plugin, target,
                        () -> plugin.getDisguiseManager().applyDisguise(target, profile));
            } else if (SUB_NO_STATE.equals(type) || SUB_UNDISGUISE.equals(type)) {
                UUID targetUuid = parseUuid(in.readUTF());
                in.readUTF();
                if (targetUuid == null || !targetUuid.equals(player.getUniqueId())) return;
                Player target = Bukkit.getPlayer(targetUuid);
                if (target == null || !target.isOnline()) return;
                if (!acceptNonce(targetUuid, readOptionalUtf(in))) return;
                syncReceived.put(targetUuid, true);
                announceProxyControl(player);
                if (recentLocalChange(targetUuid)) return;
                plugin.getScheduler().runEntityTask(plugin, target,
                        () -> plugin.getDisguiseManager().removeDisguise(target, false));
            }
        } catch (Throwable t) {
            log.fine("[VelocityManager] Ignoring malformed payload: " + t.getMessage());
        }
    }

    private boolean isValidProxyToken(String token) {
        return token != null && MessageDigest.isEqual(
                proxyControlToken.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    private void announceProxyControl(Player player) {
        if (player == null || !player.isOnline()) return;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF(SUB_CONTROL_KEY);
                out.writeUTF(player.getUniqueId().toString());
                out.writeUTF(proxyControlToken);
            }
            player.sendPluginMessage(plugin, CHANNEL, bos.toByteArray());
        } catch (IOException e) {
            log.warning("[VelocityManager] Could not announce proxy control: " + e.getMessage());
        }
    }

    private void handleProxyReload(Player carrier, boolean consoleRequest) {
        if (consoleRequest) {
            plugin.getScheduler().runTask(plugin, () -> reloadFromProxy(carrier, true));
            return;
        }
        plugin.getScheduler().runEntityTask(plugin, carrier, () -> {
            if (!carrier.isOnline()) return;
            if (!carrier.hasPermission(plugin.getSettingsManager().getPermissionReload())) {
                carrier.sendMessage(plugin.getMessageManager().get("messages.no-permission"));
                sendReloadResult(carrier, false);
                return;
            }
            plugin.getScheduler().runTask(plugin, () -> reloadFromProxy(carrier, false));
        });
    }

    private void reloadFromProxy(Player carrier, boolean consoleRequest) {
        boolean success;
        try {
            plugin.reloadConfiguration();
            success = true;
            log.info("[VelocityManager] Configuration reloaded from Velocity.");
        } catch (RuntimeException e) {
            success = false;
            log.warning("[VelocityManager] Remote configuration reload failed: " + e.getMessage());
        }

        boolean reloadSucceeded = success;
        plugin.getScheduler().runEntityTask(plugin, carrier, () -> {
            if (!carrier.isOnline()) return;
            if (!consoleRequest) {
                carrier.sendMessage(plugin.getMessageManager().get(
                        reloadSucceeded ? "messages.reloaded" : "messages.reload-failed"));
            }
            sendReloadResult(carrier, reloadSucceeded);
        });
    }

    private void sendReloadResult(Player player, boolean success) {
        if (player == null || !player.isOnline()) return;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF(SUB_RELOAD_RESULT);
                out.writeUTF(player.getUniqueId().toString());
                out.writeBoolean(success);
            }
            player.sendPluginMessage(plugin, CHANNEL, bos.toByteArray());
        } catch (IOException e) {
            log.fine("[VelocityManager] Could not report reload result: " + e.getMessage());
        }
    }

    private String readOptionalUtf(DataInputStream in) throws IOException {
        return in.available() > 0 ? in.readUTF() : "";
    }

    /**
     * Proxy replies must echo the random nonce from the latest SYNC_REQUEST.
     * A modified client cannot read backend→proxy traffic, so it cannot forge
     * a DISGUISE/NO_STATE payload for its own account.
     */
    private boolean acceptNonce(UUID uuid, String nonce) {
        if (!plugin.getSettingsManager().requireSyncNonce()) return true;
        PendingNonce pending = pendingNonces.get(uuid);
        if (pending == null) {
            log.fine("[VelocityManager] Rejected proxy reply without a pending sync request.");
            return false;
        }
        if (System.currentTimeMillis() - pending.at() > 15_000L) {
            pendingNonces.remove(uuid, pending);
            return false;
        }
        if (!pending.value().equals(nonce)) {
            log.fine("[VelocityManager] Rejected proxy reply with an invalid sync nonce.");
            return false;
        }
        return true;
    }

    private UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private boolean recentLocalChange(UUID uuid) {
        Long changed = localChangeAt.get(uuid);
        return changed != null && System.currentTimeMillis() - changed < 2000L;
    }

    private DisguiseProfile decodeDisguise(DataInputStream in, Player player) throws IOException {
        String fakeName = in.readUTF();
        String target = in.readUTF();
        String prefix = in.readUTF();
        String suffix = in.readUTF();
        String primary = in.readUTF();
        String textureValue = in.readUTF();
        String textureSignature = in.readUTF();
        int groupCount = Math.max(0, Math.min(256, in.readInt()));
        List<String> groups = new ArrayList<>(groupCount);
        for (int i = 0; i < groupCount; i++) groups.add(in.readUTF());

        DisguiseProfile profile = new DisguiseProfile(player.getUniqueId());
        profile.setName(fakeName);
        profile.setSkin(fakeName);
        profile.setPrefix(prefix);
        profile.setSuffix(suffix);
        profile.setPrimaryGroup(primary);
        profile.setGroups(groups);
        if (!target.isEmpty()) {
            try {
                profile.setTargetUuid(UUID.fromString(target));
            } catch (IllegalArgumentException ignored) {
            }
        }
        profile.setTextureValue(textureValue);
        profile.setTextureSignature(textureSignature);
        return profile;
    }
}
