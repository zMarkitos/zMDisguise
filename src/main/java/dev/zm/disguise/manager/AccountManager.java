package dev.zm.disguise.manager;

import dev.zm.disguise.zMDisguise;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Network-aware account lookup and local player directory.
 *
 * The directory is refreshed asynchronously and cached with a TTL so GUI
 * rendering never walks offline players or calls Mojang per item.
 */
public class AccountManager {

    public record PlayerEntry(UUID uuid, String name, long lastPlayed, boolean online) {
    }

    private static final Pattern ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F]{32})\"");

    private final zMDisguise plugin;
    private final HttpClient http;
    private final ExecutorService httpExecutor;
    private final AtomicReference<List<PlayerEntry>> directory = new AtomicReference<>(List.of());
    private final AtomicReference<Map<String, UUID>> directoryIndex = new AtomicReference<>(Map.of());
    private final AtomicReference<Long> lastRefresh = new AtomicReference<>(0L);
    private final Map<String, UUID> mojangCache = new java.util.concurrent.ConcurrentHashMap<>();
    private CompletableFuture<List<PlayerEntry>> refreshFuture;
    private volatile boolean closed;

    public AccountManager(zMDisguise plugin) {
        this.plugin = plugin;
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "zMDisguise-Account-HTTP");
            thread.setDaemon(true);
            return thread;
        };
        this.httpExecutor = Executors.newFixedThreadPool(2, factory);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .executor(httpExecutor)
                .build();
    }

    /** Refreshes the local directory if it is older than the configured TTL. */
    public CompletableFuture<List<PlayerEntry>> getDirectory() {
        if (closed) return CompletableFuture.completedFuture(directory.get());
        long ttl = plugin.getSettingsManager().getDirectoryCacheSeconds() * 1000L;
        long now = System.currentTimeMillis();
        if (now - lastRefresh.get() <= ttl && !directory.get().isEmpty()) {
            return CompletableFuture.completedFuture(directory.get());
        }
        return refreshDirectory();
    }

    public synchronized CompletableFuture<List<PlayerEntry>> refreshDirectory() {
        if (closed) return CompletableFuture.completedFuture(directory.get());
        if (refreshFuture != null && !refreshFuture.isDone()) {
            // A refresh is already running (startup, timer or /reload): share
            // it instead of launching overlapping snapshots of Bukkit's list.
            return refreshFuture;
        }
        CompletableFuture<List<PlayerEntry>> future = new CompletableFuture<>();
        refreshFuture = future;
        future.whenComplete((result, error) -> {
            synchronized (this) {
                if (refreshFuture == future) refreshFuture = null;
            }
        });
        // Bukkit's player list APIs are not thread-safe. Snapshot them on the
        // main/global thread, then sort and index off-thread.
        plugin.getScheduler().runTask(plugin, () -> {
            if (closed) {
                future.complete(directory.get());
                return;
            }
            List<PlayerEntry> snapshot;
            try {
                snapshot = snapshotPlayers();
            } catch (Throwable t) {
                future.complete(directory.get());
                return;
            }
            plugin.getScheduler().runTaskAsync(plugin, () -> buildDirectory(snapshot, future));
        });
        return future;
    }

    /** Must run on the main/global thread. */
    private List<PlayerEntry> snapshotPlayers() {
        int max = Math.max(50, plugin.getSettingsManager().getMaxDirectoryEntries());
        List<PlayerEntry> snapshot = new ArrayList<>(Math.min(max * 2, 4096));
        for (Player online : Bukkit.getOnlinePlayers()) {
            snapshot.add(new PlayerEntry(online.getUniqueId(), online.getName(),
                    Long.MAX_VALUE, true));
        }
        try {
            for (OfflinePlayer offline : Bukkit.getOfflinePlayers()) {
                if (offline.getName() == null) continue;
                snapshot.add(new PlayerEntry(offline.getUniqueId(), offline.getName(),
                        offline.getLastPlayed(), false));
                if (snapshot.size() >= max * 2) break;
            }
        } catch (Throwable ignored) {
        }
        return snapshot;
    }

    private void buildDirectory(List<PlayerEntry> snapshot, CompletableFuture<List<PlayerEntry>> future) {
        if (closed) {
            future.complete(directory.get());
            return;
        }
        try {
            int max = Math.max(50, plugin.getSettingsManager().getMaxDirectoryEntries());
            Map<UUID, PlayerEntry> merged = new HashMap<>(snapshot.size() * 2);
            for (PlayerEntry entry : snapshot) {
                PlayerEntry previous = merged.get(entry.uuid());
                // Online entries win over offline duplicates.
                if (previous == null || entry.online()) merged.put(entry.uuid(), entry);
            }

            List<PlayerEntry> list = new ArrayList<>(merged.values());
            list.sort(Comparator.comparingLong(PlayerEntry::lastPlayed).reversed()
                    .thenComparing(PlayerEntry::name, String.CASE_INSENSITIVE_ORDER));
            if (list.size() > max) list = new ArrayList<>(list.subList(0, max));

            Map<String, UUID> index = new HashMap<>(list.size() * 2);
            for (PlayerEntry entry : list) {
                index.put(entry.name().toLowerCase(Locale.ROOT), entry.uuid());
            }
            directory.set(Collections.unmodifiableList(list));
            directoryIndex.set(index);
            lastRefresh.set(System.currentTimeMillis());
            future.complete(list);
        } catch (Throwable t) {
            future.complete(directory.get());
        }
    }

    /**
     * Resolves a name to a real account UUID.
     *
     * Order: connected player → local directory → Mojang. The Mojang step is
     * what makes offline-mode servers able to copy a real account's skin.
     */
    public CompletableFuture<Optional<UUID>> resolve(String name) {
        if (closed || name == null || name.isEmpty()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        Optional<UUID> immediate = resolveLocal(name);
        if (immediate.isPresent()) return CompletableFuture.completedFuture(immediate);

        CompletableFuture<Optional<UUID>> future = new CompletableFuture<>();
        plugin.getScheduler().runTaskAsync(plugin, () -> {
            UUID uuid = lookupMojang(name);
            if (uuid != null) {
                cacheMojang(name, uuid);
                future.complete(Optional.of(uuid));
                return;
            }
            // A fresh local scan can still find an offline-mode account that
            // has never been looked up through Mojang.
            plugin.getScheduler().runTask(plugin, () -> {
                try {
                    for (OfflinePlayer offline : Bukkit.getOfflinePlayers()) {
                        if (offline.getName() != null && offline.getName().equalsIgnoreCase(name)) {
                            future.complete(Optional.of(offline.getUniqueId()));
                            return;
                        }
                    }
                } catch (Throwable ignored) {
                }
                future.complete(Optional.empty());
            });
        });
        return future;
    }

    /** Main-thread-only fast path. */
    private Optional<UUID> resolveLocal(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return Optional.of(online.getUniqueId());

        UUID local = directoryIndex.get().get(name.toLowerCase(Locale.ROOT));
        if (local != null) return Optional.of(local);

        UUID cached = mojangCache.get(name.toLowerCase(Locale.ROOT));
        return Optional.ofNullable(cached);
    }

    private void cacheMojang(String name, UUID uuid) {
        String key = name.toLowerCase(Locale.ROOT);
        if (mojangCache.size() >= 2000) mojangCache.clear();
        mojangCache.put(key, uuid);
    }

    public boolean isOnline(String name) {
        return Bukkit.getPlayerExact(name) != null;
    }

    public Optional<PlayerEntry> findEntry(String name) {
        if (name == null) return Optional.empty();
        String key = name.toLowerCase(Locale.ROOT);
        for (PlayerEntry entry : directory.get()) {
            if (entry.name().toLowerCase(Locale.ROOT).equals(key)) return Optional.of(entry);
        }
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return Optional.of(new PlayerEntry(online.getUniqueId(), online.getName(),
                    Long.MAX_VALUE, true));
        }
        return Optional.empty();
    }

    private UUID lookupMojang(String name) {
        // Current endpoint first; the legacy one is only a fallback because it
        // is slower and occasionally returns random 403s.
        UUID uuid = lookupMojangFrom("https://api.minecraftservices.com/minecraft/profile/lookup/name/"
                + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8));
        if (uuid != null) return uuid;
        return lookupMojangFrom("https://api.mojang.com/users/profiles/minecraft/"
                + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8));
    }

    private UUID lookupMojangFrom(String url) {
        if (closed) return null;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json")
                    .header("User-Agent", "zMDisguise/1.2 (account lookup)")
                    .GET()
                    .build();
            HttpResponse<String> response =
                    http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) return null;
            Matcher matcher = ID_PATTERN.matcher(response.body());
            if (!matcher.find()) return null;
            String id = matcher.group(1);
            return new UUID(
                    Long.parseUnsignedLong(id.substring(0, 16), 16),
                    Long.parseUnsignedLong(id.substring(16, 32), 16));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Releases the HTTP client and any pending directory snapshot. */
    public void shutdown() {
        closed = true;
        clear();
        synchronized (this) {
            if (refreshFuture != null) {
                refreshFuture.complete(directory.get());
                refreshFuture = null;
            }
        }
        httpExecutor.shutdownNow();
        try {
            HttpClient.class.getMethod("close").invoke(http);
        } catch (Throwable ignored) {
            // Java 17's HttpClient is not AutoCloseable.
        }
    }

    public void clear() {
        directory.set(List.of());
        directoryIndex.set(Map.of());
        mojangCache.clear();
        lastRefresh.set(0L);
    }
}
