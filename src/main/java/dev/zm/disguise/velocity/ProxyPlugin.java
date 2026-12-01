package dev.zm.disguise.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.scheduler.ScheduledTask;
import dev.zm.disguise.util.Text;
import org.slf4j.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Velocity-side authority for the active disguise state.
 *
 * <p>The proxy never opens inventories. Backends with the companion own the
 * player layer. The proxy stores state, answers {@code SYNC_REQUEST} with
 * {@code DISGUISE} or {@code NO_STATE}, and registers administrative commands
 * that relay to authenticated backend companions.</p>
 */
@Plugin(id = "zmdisguise", name = "zMDisguise", version = "1.1.0", authors = {"zMarkitos_"})
public class ProxyPlugin {

    private static final String VERSION = "1.1.0";
    private static final MinecraftChannelIdentifier CHANNEL =
            MinecraftChannelIdentifier.from("zmdisguise:main");
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_]{1,16}");
    private static final int MAX_PAYLOAD = 1_048_576;
    private static final long SYNC_DEDUPE_MS = 1500L;

    private record SyncMark(byte[] payload, long at) {
    }

    private final ProxyServer server;
    private final Logger logger;
    private final Path dataDirectory;

    private final Map<String, Long> companionServers = new ConcurrentHashMap<>();
    private final Map<String, String> backendControlTokens = new ConcurrentHashMap<>();
    private final Map<UUID, String> handshakeConfirmed = new ConcurrentHashMap<>();
    private final Map<String, SyncMark> lastSync = new ConcurrentHashMap<>();
    private final Map<UUID, String> syncNonces = new ConcurrentHashMap<>();

    private ProxyConfig config;
    private ProxyStore store;
    private ScheduledTask saveTask;
    private CommandMeta commandMeta;

    @Inject
    public ProxyPlugin(ProxyServer server, Logger logger, @DataDirectory Path dataDirectory) {
        this.server = server;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialization(ProxyInitializeEvent event) {
        long startTime = System.currentTimeMillis();
        config = new ProxyConfig(getClass(), dataDirectory, logger);
        config.load();
        store = new ProxyStore(dataDirectory, logger);
        store.load();
        store.cleanup(uuid -> false);

        server.getChannelRegistrar().register(CHANNEL);
        registerCommand();
        saveTask = server.getScheduler().buildTask(this,
                        () -> store.saveIfDirty(uuid -> server.getPlayer(uuid).isPresent()))
                .repeat(5, TimeUnit.SECONDS).schedule();

        for (Player player : server.getAllPlayers()) {
            player.getCurrentServer().ifPresent(connection -> handshake(player, connection));
        }

        printStartupMessage(System.currentTimeMillis() - startTime);
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        long startTime = System.currentTimeMillis();
        if (saveTask != null) saveTask.cancel();
        if (store != null) store.saveNow();
        if (commandMeta != null) server.getCommandManager().unregister(commandMeta);
        backendControlTokens.clear();
        companionServers.clear();
        handshakeConfirmed.clear();
        lastSync.clear();
        syncNonces.clear();
        server.getChannelRegistrar().unregister(CHANNEL);
        printShutdownMessage(System.currentTimeMillis() - startTime);
    }

    private void printStartupMessage(long ms) {
        sendConsoleMessage("<dark_gray>──────────────────────────────────────────");
        sendConsoleMessage("<gradient:#00D76B:#00FF7F><b>zMDisguise</b></gradient> <gray>v" + VERSION
                + " <dark_gray>by <white>zMarkitos_");
        sendConsoleMessage("");
        sendConsoleMessage("  <dark_gray>• <gray>Platform:         <color:#6C8EBF>Velocity");
        sendConsoleMessage("  <dark_gray>• <gray>Active disguises: <color:#2ECC71>" + store.stateCount());
        sendConsoleMessage("  <dark_gray>• <gray>Sync authority:   <color:#2ECC71>Proxy");
        sendConsoleMessage("  <dark_gray>• <gray>Keep on relog:    "
                + (config.keepOnRelog() ? "<color:#2ECC71>Enabled" : "<color:#E74C3C>Disabled"));
        sendConsoleMessage("  <dark_gray>• <gray>Plugin messaging: <color:#2ECC71>Registered");
        sendConsoleMessage("");
        sendConsoleMessage("<color:#2ECC71>✔ <white>Plugin enabled successfully <gray>(" + ms + "ms)");
        sendConsoleMessage("<dark_gray>──────────────────────────────────────────");
    }

    private void printShutdownMessage(long ms) {
        sendConsoleMessage("<dark_gray>──────────────────────────────────────────");
        sendConsoleMessage("<gradient:#00D76B:#00FF7F><b>zMDisguise</b></gradient> <gray>v" + VERSION
                + " <dark_gray>is shutting down...");
        sendConsoleMessage("<color:#E74C3C>✗ <white>Plugin disabled successfully <gray>(" + ms + "ms)");
        sendConsoleMessage("<dark_gray>──────────────────────────────────────────");
    }

    private void sendConsoleMessage(String message) {
        server.getConsoleCommandSource().sendMessage(Text.colorize(message));
    }

    /**
     * Formats a proxy message from the active language file. Replacements are
     * escaped before being inserted so names/server names cannot inject
     * MiniMessage tags.
     */
    private net.kyori.adventure.text.Component proxyMessage(String key, String fallback,
            String... replacements) {
        String raw = config.message(key, fallback);
        if (replacements != null) {
            for (int i = 0; i < replacements.length - 1; i += 2) {
                String token = replacements[i];
                String value = replacements[i + 1];
                if (token == null || value == null) continue;
                raw = raw.replace("{" + token + "}", Text.escapeTags(value));
            }
        }
        return Text.colorize(raw);
    }

    @Subscribe
    public void onServerPostConnect(ServerPostConnectEvent event) {
        Player player = event.getPlayer();
        player.getCurrentServer().ifPresent(connection -> handshake(player, connection));
    }

    private void handshake(Player player, ServerConnection connection) {
        String serverName = connection.getServer().getServerInfo().getName();
        handshakeConfirmed.remove(player.getUniqueId());
        sendPing(connection, player);

        server.getScheduler().buildTask(this, () -> {
            if (!player.isActive()) return;
            String currentServer = player.getCurrentServer()
                    .map(current -> current.getServer().getServerInfo().getName())
                    .orElse("");
            if (!serverName.equals(currentServer)) return;
            String confirmedServer = handshakeConfirmed.remove(player.getUniqueId());
            boolean confirmed = serverName.equals(confirmedServer);
            if (confirmed || isCompanion(serverName)) {
                sendSync(connection, player);
            } else if (config.warnUnsupportedServer()) {
                player.sendMessage(Text.colorize(config.unsupportedServerMessage()
                        .replace("{server}", Text.escapeTags(serverName))));
            }
        }).delay(config.handshakeTimeoutMillis(), TimeUnit.MILLISECONDS).schedule();
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        Player player = event.getPlayer();
        handshakeConfirmed.remove(player.getUniqueId());
        syncNonces.remove(player.getUniqueId());
        String prefix = player.getUniqueId().toString();
        lastSync.keySet().removeIf(key -> key.startsWith(prefix));
        if (store == null) return;

        ProxyStore.State state = store.get(player.getUniqueId());
        if (state == null) return;
        if (config.keepOnRelog()) {
            store.touch(player.getUniqueId());
        } else {
            store.remove(player.getUniqueId());
        }
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!CHANNEL.equals(event.getIdentifier())) return;
        if (!(event.getSource() instanceof ServerConnection connection)) return;
        if (event.getData().length > MAX_PAYLOAD) return;
        event.setResult(PluginMessageEvent.ForwardResult.handled());

        Player player = connection.getPlayer();
        String serverName = connection.getServer().getServerInfo().getName();

        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(event.getData()))) {
            String type = in.readUTF();
            if ("CONTROL_KEY".equals(type)) {
                UUID claimed = parseUuid(in.readUTF());
                String token = in.readUTF();
                if (!player.getUniqueId().equals(claimed)
                        || token.length() < 32 || token.length() > 128) return;
                backendControlTokens.put(serverName, token);
                markCompanion(serverName, player.getUniqueId());
            } else if ("RELOAD_RESULT".equals(type)) {
                UUID claimed = parseUuid(in.readUTF());
                boolean success = in.readBoolean();
                if (!player.getUniqueId().equals(claimed)) return;
                if (success) {
                    logger.info("Backend {} reloaded zMDisguise configuration.", serverName);
                } else {
                    logger.warn("Backend {} rejected or failed to reload zMDisguise configuration.", serverName);
                }
            } else if ("PRESENT".equals(type)) {
                UUID claimed = parseUuid(in.readUTF());
                in.readUTF();
                if (!player.getUniqueId().equals(claimed)) return;
                markCompanion(serverName, player.getUniqueId());
            } else if ("SYNC_REQUEST".equals(type)) {
                UUID claimed = parseUuid(in.readUTF());
                String nonce = readOptionalUtf(in);
                if (!player.getUniqueId().equals(claimed)) return;
                if (!nonce.isEmpty()) syncNonces.put(claimed, nonce);
                markCompanion(serverName, player.getUniqueId());
                sendSync(connection, player);
            } else if ("DISGUISE".equals(type)) {
                UUID claimed = parseUuid(in.readUTF());
                in.readUTF();
                if (!player.getUniqueId().equals(claimed)) return;
                ProxyStore.State state = decodeDisguise(in);
                if (state.fakeName() == null || !NAME.matcher(state.fakeName()).matches()) return;
                markCompanion(serverName, player.getUniqueId());
                store.put(player.getUniqueId(), state);
                lastSync.remove(player.getUniqueId() + "|" + serverName);
                syncCurrentServer(player, connection);
            } else if ("UNDISGUISE".equals(type)) {
                UUID claimed = parseUuid(in.readUTF());
                in.readUTF();
                if (!player.getUniqueId().equals(claimed)) return;
                markCompanion(serverName, player.getUniqueId());
                store.remove(player.getUniqueId());
                lastSync.remove(player.getUniqueId() + "|" + serverName);
                syncCurrentServer(player, connection);
            }
        } catch (Throwable t) {
            logger.debug("Ignoring malformed zMDisguise payload: {}", t.getMessage());
        }
    }

    private void registerCommand() {
        CommandMeta meta = server.getCommandManager().metaBuilder("zmdisguise")
                .aliases("zmd")
                .plugin(this)
                .build();
        server.getCommandManager().register(meta, new SimpleCommand() {
            @Override
            public void execute(Invocation invocation) {
                executeCommand(invocation.source(), invocation.arguments());
            }

            @Override
            public List<String> suggest(Invocation invocation) {
                String[] arguments = invocation.arguments();
                if (arguments.length <= 1) {
                    String partial = arguments.length == 0 ? "" : arguments[0].toLowerCase();
                    return Arrays.stream(new String[]{"help", "reload", "whois"})
                            .filter(value -> value.startsWith(partial)).toList();
                }
                return List.of();
            }

            @Override
            public boolean hasPermission(Invocation invocation) {
                return true;
            }
        });
        commandMeta = meta;
    }

    private void executeCommand(CommandSource source, String[] arguments) {
        if (arguments.length == 0 || "help".equalsIgnoreCase(arguments[0])) {
            source.sendMessage(proxyMessage("proxy.help",
                    "<gray>zMDisguise: <white>/zmdisguise reload <dark_gray>| <white>/zmdisguise whois <nick>"));
            return;
        }

        if ("reload".equalsIgnoreCase(arguments[0])) {
            reloadFromCommand(source);
            return;
        }

        if ("whois".equalsIgnoreCase(arguments[0])) {
            if (arguments.length < 2) {
                source.sendMessage(proxyMessage("proxy.whois-usage",
                        "<red>Usage: /zmdisguise whois <nick>"));
            } else {
                whoisFromCommand(source, arguments[1]);
            }
            return;
        }

        source.sendMessage(proxyMessage("proxy.unknown-subcommand",
                "<red>Unknown subcommand. Use /zmdisguise help."));
    }

    private void reloadFromCommand(CommandSource source) {
        if (source instanceof Player player) {
            ServerConnection connection = player.getCurrentServer().orElse(null);
            if (connection == null) {
                player.sendMessage(proxyMessage("proxy.no-backend",
                        "<red>You are not connected to a backend."));
                return;
            }
            String serverName = connection.getServer().getServerInfo().getName();
            String token = backendControlTokens.get(serverName);
            if (token == null || !sendBackendReload(connection, player, token, false)) {
                player.sendMessage(proxyMessage("proxy.reload-backend-not-ready",
                        "<red>The backend is not ready to receive the reload yet."));
                return;
            }
            player.sendMessage(proxyMessage("proxy.reload-request-sent",
                    "<gray>Reload request sent to the backend; your permission will be checked there."));
            return;
        }

        try {
            config.load();
        } catch (RuntimeException e) {
            logger.warn("Could not reload Velocity configuration: {}", e.getMessage());
            source.sendMessage(proxyMessage("proxy.reload-failed",
                    "<red>Could not reload the Velocity configuration."));
            return;
        }

        Map<String, ServerConnection> carriers = new ConcurrentHashMap<>();
        for (Player player : server.getAllPlayers()) {
            player.getCurrentServer().ifPresent(connection ->
                    carriers.putIfAbsent(connection.getServer().getServerInfo().getName(), connection));
        }

        int sent = 0;
        int skipped = 0;
        for (Map.Entry<String, ServerConnection> entry : carriers.entrySet()) {
            String token = backendControlTokens.get(entry.getKey());
            if (token != null && sendBackendReload(entry.getValue(), entry.getValue().getPlayer(),
                    token, true)) {
                sent++;
            } else {
                skipped++;
            }
        }

        source.sendMessage(proxyMessage("proxy.reload-result",
                "<green>Velocity configuration reloaded. <gray>Request sent to {sent} backend(s); "
                        + "{skipped} skipped because no player is connected or handshake is missing.",
                "sent", String.valueOf(sent), "skipped", String.valueOf(skipped)));
    }

    private boolean sendBackendReload(ServerConnection connection, Player carrier,
            String token, boolean consoleRequest) {
        if (connection == null || carrier == null || token == null) return false;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF("RELOAD_CONFIG");
                out.writeUTF(carrier.getUniqueId().toString());
                out.writeUTF(token);
                out.writeBoolean(consoleRequest);
            }
            return connection.sendPluginMessage(CHANNEL, bos.toByteArray());
        } catch (IOException e) {
            logger.warn("Could not send reload request to backend: {}", e.getMessage());
            return false;
        }
    }

    private void whoisFromCommand(CommandSource source, String fakeName) {
        if (fakeName == null || !NAME.matcher(fakeName).matches()) {
            source.sendMessage(proxyMessage("proxy.whois-invalid-name",
                    "<red>The name must contain between 1 and 16 valid characters."));
            return;
        }
        if (source instanceof Player player) {
            ServerConnection connection = player.getCurrentServer().orElse(null);
            if (connection == null) {
                player.sendMessage(proxyMessage("proxy.no-backend",
                        "<red>You are not connected to a backend."));
                return;
            }
            String token = backendControlTokens.get(connection.getServer().getServerInfo().getName());
            if (token == null || !sendWhoisRequest(connection, player, token, fakeName)) {
                player.sendMessage(proxyMessage("proxy.whois-backend-not-ready",
                        "<red>The backend is not ready to look up that identity yet."));
            }
            return;
        }

        for (Map.Entry<UUID, ProxyStore.State> entry : store.states().entrySet()) {
            ProxyStore.State state = entry.getValue();
            if (state.fakeName() == null || !state.fakeName().equalsIgnoreCase(fakeName)) continue;
            String realName = server.getPlayer(entry.getKey())
                    .map(Player::getUsername).orElse(entry.getKey().toString());
            source.sendMessage(proxyMessage("proxy.whois-found",
                    "<gray>{name} belongs to <white>{real_name}",
                    "name", fakeName, "real_name", realName));
            return;
        }
        source.sendMessage(proxyMessage("proxy.whois-not-found",
                "<red>Identity {name} was not found.", "name", fakeName));
    }

    private boolean sendWhoisRequest(ServerConnection connection, Player player,
            String token, String fakeName) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF("WHOIS_REQUEST");
                out.writeUTF(player.getUniqueId().toString());
                out.writeUTF(token);
                out.writeUTF(fakeName);
            }
            return connection.sendPluginMessage(CHANNEL, bos.toByteArray());
        } catch (IOException e) {
            logger.warn("Could not send whois request to backend: {}", e.getMessage());
            return false;
        }
    }

    private void markCompanion(String serverName, UUID player) {
        companionServers.put(serverName, System.currentTimeMillis());
        if (player != null) handshakeConfirmed.put(player, serverName);
    }

    private void syncCurrentServer(Player player, ServerConnection source) {
        if (player == null || !player.isActive()) return;
        player.getCurrentServer().ifPresent(current -> {
            String sourceName = source.getServer().getServerInfo().getName();
            String currentName = current.getServer().getServerInfo().getName();
            if (!currentName.equals(sourceName) && isCompanion(currentName)) {
                sendSync(current, player);
            }
        });
    }

    private boolean isCompanion(String serverName) {
        Long seen = companionServers.get(serverName);
        return seen != null && System.currentTimeMillis() - seen <= config.companionTimeoutMillis();
    }

    private void sendPing(ServerConnection connection, Player player) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF("PING");
                out.writeUTF(player.getUniqueId().toString());
                out.writeUTF(player.getUsername());
            }
            connection.sendPluginMessage(CHANNEL, bos.toByteArray());
        } catch (Throwable ignored) {
        }
    }

    private void sendSync(ServerConnection connection, Player player) {
        ProxyStore.State state = store.get(player.getUniqueId());
        if (state != null && (state.fakeName() == null || !NAME.matcher(state.fakeName()).matches())) {
            state = null;
        }
        byte[] payload = state != null ? encodeState(player, state) : encodeClear(player);
        if (payload.length == 0) return;

        long now = System.currentTimeMillis();
        String key = player.getUniqueId() + "|" + connection.getServer().getServerInfo().getName();
        SyncMark previous = lastSync.get(key);
        if (previous != null && now - previous.at() < SYNC_DEDUPE_MS
                && Arrays.equals(previous.payload(), payload)) {
            return;
        }
        lastSync.put(key, new SyncMark(payload, now));

        try {
            connection.sendPluginMessage(CHANNEL, payload);
        } catch (Throwable ignored) {
        }
    }

    private byte[] encodeState(Player player, ProxyStore.State state) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(512);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF("DISGUISE");
                out.writeUTF(player.getUniqueId().toString());
                out.writeUTF(player.getUsername());
                out.writeUTF(nullSafe(state.fakeName()));
                out.writeUTF(state.targetUuid() != null ? state.targetUuid().toString() : "");
                out.writeUTF(nullSafe(state.prefix()));
                out.writeUTF(nullSafe(state.suffix()));
                out.writeUTF(nullSafe(state.primaryGroup()));
                out.writeUTF(nullSafe(state.textureValue()));
                out.writeUTF(nullSafe(state.textureSignature()));
                out.writeInt(state.groups().size());
                for (String group : state.groups()) out.writeUTF(nullSafe(group));
                out.writeUTF(syncNonces.getOrDefault(player.getUniqueId(), ""));
            }
            return bos.toByteArray();
        } catch (IOException e) {
            return new byte[0];
        }
    }

    private byte[] encodeClear(Player player) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
            try (DataOutputStream out = new DataOutputStream(bos)) {
                out.writeUTF("NO_STATE");
                out.writeUTF(player.getUniqueId().toString());
                out.writeUTF(player.getUsername());
                out.writeUTF(syncNonces.getOrDefault(player.getUniqueId(), ""));
            }
            return bos.toByteArray();
        } catch (IOException e) {
            return new byte[0];
        }
    }

    private ProxyStore.State decodeDisguise(DataInputStream in) throws IOException {
        String fakeName = in.readUTF();
        String target = in.readUTF();
        String prefix = in.readUTF();
        String suffix = in.readUTF();
        String primary = in.readUTF();
        String value = in.readUTF();
        String signature = in.readUTF();
        int count = Math.max(0, Math.min(256, in.readInt()));
        List<String> groups = new ArrayList<>(count);
        for (int i = 0; i < count; i++) groups.add(in.readUTF());
        UUID targetUuid = null;
        if (!target.isEmpty()) {
            try {
                targetUuid = UUID.fromString(target);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return new ProxyStore.State(fakeName, targetUuid, value, signature,
                prefix, suffix, primary, groups);
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String readOptionalUtf(DataInputStream in) throws IOException {
        return in.available() > 0 ? in.readUTF() : "";
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }
}
