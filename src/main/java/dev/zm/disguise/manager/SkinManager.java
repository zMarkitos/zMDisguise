package dev.zm.disguise.manager;

import dev.zm.disguise.model.SkinData;
import dev.zm.disguise.util.ExpiringCache;
import dev.zm.disguise.zMDisguise;
import net.skinsrestorer.api.SkinsRestorer;
import net.skinsrestorer.api.SkinsRestorerProvider;
import net.skinsrestorer.api.property.InputDataResult;
import net.skinsrestorer.api.property.SkinProperty;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves skins without requiring {@code online-mode=true}.
 *
 * <p>Resolution order: memory cache, SkinsRestorer local storage, Mojang
 * name lookup (batched when possible) and the Mojang session profile. Network
 * I/O never runs on the server thread.</p>
 *
 * <p>Performance notes:</p>
 * <ul>
 *   <li>Name lookups are batched in groups of ten through Mojang's bulk
 *       endpoint, which turns a full GUI page into a handful of requests
 *       instead of one request per head.</li>
 *   <li>The HTTP client owns a separate small executor, so currency/selector
 *       threads can never starve its internal callbacks.</li>
 *   <li>Transient failures are cached briefly (seconds), not for the full
 *       positive TTL, so a temporary 429/5xx never leaves a head blank for an
 *       hour.</li>
 *   <li>Every queue is bounded and every future is completed, including on
 *       shutdown, so no request can leak a player/menu reference.</li>
 * </ul>
 */
public class SkinManager {

    /** A single skin lookup request. The UUID may be an offline-mode UUID. */
    public record Request(String name, UUID knownUuid) {
    }

    private static final Pattern ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F]{32})\"");
    private static final Pattern NAME_PATTERN = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern OBJECT_PATTERN = Pattern.compile("\\{[^{}]*}");
    private static final Pattern TEXTURE_PATTERN = Pattern.compile(
            "\"value\"\\s*:\\s*\"([^\"]+)\"(?:\\s*,\\s*\"signature\"\\s*:\\s*\"([^\"]*)\")?",
            Pattern.DOTALL);

    private static final int MAX_BULK_NAMES = 10;
    private static final int MAX_NAME_LENGTH = 128;
    private static final int TEXTURE_TASKS_PER_CHUNK = 8;
    private static final long UUID_CACHE_TTL_MS = 6 * 60 * 60 * 1000L;
    /** A real account without a custom skin will rarely change within 10 min. */
    private static final long NO_SKIN_TTL_MS = 10 * 60 * 1000L;
    private static final String USER_AGENT = "zMDisguise/1.2 (skin resolver)";
    private static final String BULK_URL =
            "https://api.minecraftservices.com/minecraft/profile/lookup/bulk/byname";
    private static final String LOOKUP_URL =
            "https://api.minecraftservices.com/minecraft/profile/lookup/name/";
    private static final String LEGACY_LOOKUP_URL =
            "https://api.mojang.com/users/profiles/minecraft/";
    private static final String SESSION_URL =
            "https://sessionserver.mojang.com/session/minecraft/profile/";

    private record Lookup(String key, String name, UUID knownUuid,
            CompletableFuture<SkinData> future) {
    }

    private record HttpResult(int status, String body) {
    }

    /**
     * @param data       parsed textures (or {@link SkinData#EMPTY})
     * @param definitive {@code true} when Mojang explicitly said there is no
     *                   skin/profile, {@code false} for transient failures
     */
    private record TextureResult(SkinData data, boolean definitive) {
    }

    /**
     * @param uuids       resolved names, or {@code null} when the request could
     *                    not be performed
     * @param rateLimited {@code true} when Mojang asked us to slow down, so the
     *                    caller must not fall back to per-name requests
     */
    private record BulkResult(Map<String, UUID> uuids, boolean rateLimited) {
    }

    private final zMDisguise plugin;
    private final ExpiringCache<String, SkinData> skinCache;
    private final ExpiringCache<String, UUID> uuidCache;
    private final ConcurrentHashMap<String, CompletableFuture<SkinData>> inFlight =
            new ConcurrentHashMap<>();
    private final ThreadPoolExecutor executor;
    private final ExecutorService httpExecutor;
    private final HttpClient http;
    private final long negativeTtlMillis;
    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile boolean skinsRestorerEnabled;
    private SkinsRestorer skinsRestorer;

    public SkinManager(zMDisguise plugin) {
        this.plugin = plugin;
        long ttl = plugin.getSettingsManager().getSkinCacheTtlSeconds() * 1000L;
        int maxSize = plugin.getSettingsManager().getSkinCacheMaxSize();
        this.skinCache = new ExpiringCache<>(ttl, maxSize);
        this.uuidCache = new ExpiringCache<>(UUID_CACHE_TTL_MS, maxSize);
        this.negativeTtlMillis =
                plugin.getSettingsManager().getSkinNegativeCacheSeconds() * 1000L;

        int threads = plugin.getSettingsManager().getSkinRequestThreads();
        ThreadFactory workerFactory = daemonFactory("zMDisguise-Skin");
        this.executor = new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(512), workerFactory, new ThreadPoolExecutor.AbortPolicy());
        this.executor.allowCoreThreadTimeOut(true);

        ThreadFactory httpFactory = daemonFactory("zMDisguise-Skin-HTTP");
        this.httpExecutor = Executors.newFixedThreadPool(2, httpFactory);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .executor(httpExecutor)
                .build();
    }

    private static ThreadFactory daemonFactory(String prefix) {
        return runnable -> {
            Thread thread = new Thread(runnable, prefix);
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * Connects to SkinsRestorer. Defensive because its API has changed between
     * major versions; a failure only disables this source.
     */
    public void register() {
        try {
            skinsRestorer = SkinsRestorerProvider.get();
            skinsRestorerEnabled = skinsRestorer != null;
        } catch (Throwable t) {
            skinsRestorerEnabled = false;
            skinsRestorer = null;
        }
    }

    public boolean isEnabled() {
        return skinsRestorerEnabled && skinsRestorer != null;
    }

    /** Never blocks the calling thread. */
    public CompletableFuture<SkinData> resolve(String name) {
        return resolve(name, null);
    }

    /** Uses a known online-mode UUID to avoid the extra name lookup request. */
    public CompletableFuture<SkinData> resolve(String name, UUID knownUuid) {
        if (!anyValidName(name)) return CompletableFuture.completedFuture(SkinData.EMPTY);
        String normalized = name.trim();
        Map<String, CompletableFuture<SkinData>> futures =
                resolveAll(Collections.singletonList(new Request(normalized, knownUuid)));
        CompletableFuture<SkinData> future = futures.get(key(normalized));
        return future != null ? future : CompletableFuture.completedFuture(SkinData.EMPTY);
    }

    /**
     * Like {@link #resolve(String, UUID)} but ignores a short-lived negative
     * entry. Used for explicit user actions (applying a disguise), where a
     * previous transient failure should not leave the new identity skinless.
     * Positive cache entries are still authoritative.
     */
    public CompletableFuture<SkinData> resolveFresh(String name, UUID knownUuid) {
        if (!anyValidName(name)) return CompletableFuture.completedFuture(SkinData.EMPTY);
        String normalized = name.trim();
        String cacheKey = key(normalized);
        SkinData cached = skinCache.get(cacheKey);
        if (cached != null && cached.isPresent()) {
            return CompletableFuture.completedFuture(cached);
        }
        if (cached != null) skinCache.invalidate(cacheKey);
        return resolve(normalized, knownUuid);
    }

    /**
     * Resolves many skins at once. The returned map is keyed by the lower-case
     * name and always contains a future for every accepted request.
     *
     * <p>Callers can use this from the GUI to prefetch a whole page with bulk
     * name lookups while still receiving one completion per head.</p>
     */
    public Map<String, CompletableFuture<SkinData>> resolveAll(Collection<Request> requests) {
        Map<String, CompletableFuture<SkinData>> result = new LinkedHashMap<>();
        if (requests == null || requests.isEmpty() || closed.get()) return result;

        List<Lookup> withUuid = new ArrayList<>();
        List<Lookup> needUuid = new ArrayList<>();

        for (Request request : requests) {
            if (request == null || !anyValidName(request.name())) continue;
            String name = request.name().trim();
            String cacheKey = key(name);
            if (result.containsKey(cacheKey)) continue;

            SkinData cached = skinCache.get(cacheKey);
            if (cached != null) {
                result.put(cacheKey, CompletableFuture.completedFuture(cached));
                continue;
            }

            CompletableFuture<SkinData> pending = new CompletableFuture<>();
            CompletableFuture<SkinData> existing = inFlight.putIfAbsent(cacheKey, pending);
            if (existing != null) {
                result.put(cacheKey, existing);
                continue;
            }

            pending.whenComplete((data, error) -> inFlight.remove(cacheKey, pending));
            result.put(cacheKey, pending);

            UUID knownUuid = request.knownUuid();
            Lookup lookup = new Lookup(cacheKey, name, knownUuid, pending);
            if (isPremiumUuid(name, knownUuid)) {
                withUuid.add(lookup);
            } else {
                needUuid.add(lookup);
            }
        }

        dispatch(withUuid);
        dispatchNameBatches(needUuid);
        return result;
    }

    /** @return true when a name is non-null, non-empty and within a sane bound. */
    private static boolean anyValidName(String name) {
        if (name == null) return false;
        String trimmed = name.trim();
        return !trimmed.isEmpty() && trimmed.length() <= MAX_NAME_LENGTH;
    }

    private void dispatch(List<Lookup> lookups) {
        if (lookups.isEmpty()) return;
        for (int start = 0; start < lookups.size(); start += TEXTURE_TASKS_PER_CHUNK) {
            List<Lookup> chunk = List.copyOf(lookups.subList(start,
                    Math.min(start + TEXTURE_TASKS_PER_CHUNK, lookups.size())));
            submit(chunk, () -> {
                for (Lookup lookup : chunk) fetchWithKnownUuid(lookup);
            });
        }
    }

    private void dispatchNameBatches(List<Lookup> lookups) {
        if (lookups.isEmpty()) return;
        for (int start = 0; start < lookups.size(); start += MAX_BULK_NAMES) {
            List<Lookup> chunk = List.copyOf(lookups.subList(start,
                    Math.min(start + MAX_BULK_NAMES, lookups.size())));
            submit(chunk, () -> resolveNameBatch(chunk));
        }
    }

    private void submit(List<Lookup> lookups, Runnable task) {
        if (closed.get()) {
            completeAll(lookups);
            return;
        }
        try {
            executor.execute(() -> {
                if (closed.get()) {
                    completeAll(lookups);
                    return;
                }
                try {
                    task.run();
                } catch (Throwable t) {
                    plugin.getLogger().log(Level.FINE,
                            "[zMDisguise] Skin task failed: " + t.getMessage(), t);
                    completeAll(lookups);
                }
            });
        } catch (RejectedExecutionException e) {
            // Saturated queue or plugin shutting down: complete the futures now
            // instead of leaving listeners waiting forever.
            plugin.getLogger().fine("[zMDisguise] Skin queue is full; skipping this batch.");
            completeAll(lookups);
        }
    }

    /** Completes any still-pending lookup with an empty result. */
    private void completeAll(List<Lookup> lookups) {
        for (Lookup lookup : lookups) {
            if (!lookup.future().isDone()) complete(lookup, SkinData.EMPTY, false);
        }
    }

    /**
     * Resolves a batch of names that do not have a usable Mojang UUID yet.
     * Local SkinsRestorer data is checked first; the remaining names go through
     * Mojang's bulk endpoint, with a single-lookup fallback.
     */
    private void resolveNameBatch(List<Lookup> chunk) {
        List<Lookup> remaining = new ArrayList<>(chunk.size());
        for (Lookup lookup : chunk) {
            SkinData local = getSkinsRestorerSkin(lookup.name());
            if (local != null && local.isPresent()) {
                complete(lookup, local);
            } else {
                remaining.add(lookup);
            }
        }
        if (remaining.isEmpty()) return;

        List<String> names = new ArrayList<>(remaining.size());
        for (Lookup lookup : remaining) names.add(lookup.name());

        BulkResult bulk = bulkLookupUuids(names);
        if (bulk.rateLimited()) {
            // Back off instead of turning a 429 into ten more requests.
            for (Lookup lookup : remaining) complete(lookup, SkinData.EMPTY, false);
            return;
        }
        if (bulk.uuids() == null) {
            // Bulk endpoint unavailable: do the normal single lookups.
            for (Lookup lookup : remaining) {
                UUID uuid = uuidCache.get(lookup.key());
                if (uuid == null) uuid = lookupUuid(lookup.name());
                if (uuid == null) {
                    // Could be a real 404 or a network failure; retry soon.
                    complete(lookup, SkinData.EMPTY, false);
                    continue;
                }
                uuidCache.put(lookup.key(), uuid);
                complete(lookup, lookupTextures(uuid));
            }
            return;
        }

        for (Lookup lookup : remaining) {
            UUID uuid = bulk.uuids().get(lookup.key());
            if (uuid == null) {
                // The bulk endpoint answered successfully and did not include
                // this name, so the account definitely does not exist.
                complete(lookup, SkinData.EMPTY, true);
                continue;
            }
            uuidCache.put(lookup.key(), uuid);
            complete(lookup, lookupTextures(uuid));
        }
    }

    private void fetchWithKnownUuid(Lookup lookup) {
        SkinData local = getSkinsRestorerSkin(lookup.name());
        if (local != null && local.isPresent()) {
            complete(lookup, local);
            return;
        }
        UUID uuid = lookup.knownUuid();
        if (uuid == null) {
            uuid = uuidCache.get(lookup.key());
            if (uuid == null) uuid = lookupUuid(lookup.name());
        }
        if (uuid == null) {
            complete(lookup, SkinData.EMPTY, false);
            return;
        }
        uuidCache.put(lookup.key(), uuid);
        complete(lookup, lookupTextures(uuid));
    }

    private void complete(Lookup lookup, TextureResult texture) {
        TextureResult result = texture != null ? texture : new TextureResult(SkinData.EMPTY, false);
        complete(lookup, result.data(), result.definitive());
    }

    private void complete(Lookup lookup, SkinData data) {
        complete(lookup, data, true);
    }

    private void complete(Lookup lookup, SkinData data, boolean definitive) {
        SkinData result = data != null ? data : SkinData.EMPTY;
        if (result.isPresent()) {
            skinCache.put(lookup.key(), result);
        } else {
            // Explicit "no skin/account" answers are cached longer; transient
            // network failures are retried after the short negative TTL.
            long ttl = definitive ? Math.max(negativeTtlMillis, NO_SKIN_TTL_MS)
                    : negativeTtlMillis;
            skinCache.put(lookup.key(), SkinData.EMPTY, ttl);
        }
        lookup.future().complete(result);
    }

    public SkinData getCached(String name) {
        return name == null ? null : skinCache.get(key(name.trim()));
    }

    public void put(String name, SkinData data) {
        if (name == null || data == null || name.trim().isEmpty()) return;
        String cacheKey = key(name.trim());
        if (data.isPresent()) {
            skinCache.put(cacheKey, data);
        } else {
            skinCache.put(cacheKey, SkinData.EMPTY, negativeTtlMillis);
        }
    }

    private static UUID offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isPremiumUuid(String name, UUID uuid) {
        return uuid != null && !uuid.equals(offlineUuid(name));
    }

    private SkinData getSkinsRestorerSkin(String playerName) {
        if (!isEnabled() || playerName == null || playerName.isEmpty()) return null;
        try {
            Optional<InputDataResult> result = skinsRestorer.getSkinStorage().findSkinData(playerName);
            if (result.isPresent()) {
                SkinProperty property = result.get().getProperty();
                if (property != null && property.getValue() != null && !property.getValue().isEmpty()) {
                    return new SkinData(property.getValue(), property.getSignature(), "skinsrestorer");
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Batched name → UUID lookup. Returns {@code null} when the endpoint could
     * not be reached, so callers can fall back to per-name lookups.
     */
    private BulkResult bulkLookupUuids(List<String> names) {
        if (names == null || names.isEmpty()) {
            return new BulkResult(Collections.emptyMap(), false);
        }
        StringBuilder payload = new StringBuilder(names.size() * 20 + 4);
        payload.append('[');
        boolean first = true;
        for (String name : names) {
            if (!first) payload.append(',');
            first = false;
            payload.append('"').append(escapeJson(name)).append('"');
        }
        payload.append(']');

        HttpResult result = request(BULK_URL, payload.toString());
        if (result == null) return new BulkResult(null, false);
        if (result.status() == 429 || result.status() >= 500) {
            return new BulkResult(Collections.emptyMap(), true);
        }
        if (result.status() == 404 || result.status() == 400) {
            return new BulkResult(Collections.emptyMap(), false);
        }
        if (result.status() != 200 || result.body() == null || result.body().isEmpty()) {
            return new BulkResult(null, false);
        }

        Map<String, UUID> uuids = new java.util.HashMap<>(names.size() * 2);
        Matcher objects = OBJECT_PATTERN.matcher(result.body());
        while (objects.find()) {
            String object = objects.group();
            Matcher idMatcher = ID_PATTERN.matcher(object);
            Matcher nameMatcher = NAME_PATTERN.matcher(object);
            if (!idMatcher.find() || !nameMatcher.find()) continue;
            UUID uuid = parseUuid(idMatcher.group(1));
            if (uuid != null) uuids.put(key(nameMatcher.group(1)), uuid);
        }
        return new BulkResult(uuids, false);
    }

    private UUID lookupUuid(String name) {
        UUID uuid = lookupUuidFrom(LOOKUP_URL + URLEncoder.encode(name, StandardCharsets.UTF_8));
        if (uuid != null) return uuid;
        // The legacy endpoint is slower and occasionally returns random 403s,
        // but it is still a useful fallback during a partial Mojang outage.
        return lookupUuidFrom(LEGACY_LOOKUP_URL + URLEncoder.encode(name, StandardCharsets.UTF_8));
    }

    private UUID lookupUuidFrom(String url) {
        HttpResult result = request(url, null);
        if (result == null || result.status() != 200 || result.body() == null) return null;
        Matcher matcher = ID_PATTERN.matcher(result.body());
        if (!matcher.find()) return null;
        return parseUuid(matcher.group(1));
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.length() != 32) return null;
        try {
            return new UUID(
                    Long.parseUnsignedLong(raw.substring(0, 16), 16),
                    Long.parseUnsignedLong(raw.substring(16, 32), 16));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private TextureResult lookupTextures(UUID uuid) {
        String undashed = uuid.toString().replace("-", "");
        HttpResult result = request(SESSION_URL + undashed + "?unsigned=false", null);
        if (result == null) return new TextureResult(SkinData.EMPTY, false);
        if (result.status() == 204 || result.status() == 404) {
            return new TextureResult(SkinData.EMPTY, true);
        }
        if (result.status() != 200 || result.body() == null) {
            return new TextureResult(SkinData.EMPTY, false);
        }
        Matcher matcher = TEXTURE_PATTERN.matcher(result.body());
        if (!matcher.find()) return new TextureResult(SkinData.EMPTY, true);
        String value = matcher.group(1);
        String signature = matcher.group(2) != null ? matcher.group(2) : "";
        return new TextureResult(new SkinData(value, signature, "mojang"), true);
    }

    /**
     * Performs a GET (when {@code body} is null) or a POST with a JSON body.
     * Retries once on 429/5xx with a short jittered backoff.
     */
    private HttpResult request(String url, String body) {
        HttpRequest request;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(6))
                    .header("Accept", "application/json")
                    .header("User-Agent", USER_AGENT);
            if (body == null) {
                builder.GET();
            } else {
                builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            }
            request = builder.build();
        } catch (RuntimeException e) {
            return null;
        }

        for (int attempt = 0; attempt < 2; attempt++) {
            if (closed.get()) return null;
            try {
                HttpResponse<String> response =
                        http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if ((status == 429 || status >= 500) && attempt == 0) {
                    if (!backoff()) return null;
                    continue;
                }
                return new HttpResult(status, response.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                if (attempt == 0 && !backoff()) return null;
            }
        }
        return null;
    }

    /** Short jittered pause; returns false when interrupted/shutting down. */
    private boolean backoff() {
        try {
            Thread.sleep(250L + ThreadLocalRandom.current().nextLong(250L));
            return !closed.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String escapeJson(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    public void cleanup() {
        skinCache.cleanup();
        uuidCache.cleanup();
    }

    public void shutdown() {
        if (!closed.compareAndSet(false, true)) return;
        skinCache.clear();
        uuidCache.clear();
        // Complete every pending future before tearing the pool down so no
        // menu/player callback is left holding a reference forever.
        for (CompletableFuture<SkinData> future : inFlight.values()) {
            future.complete(SkinData.EMPTY);
        }
        inFlight.clear();
        executor.shutdownNow();
        httpExecutor.shutdownNow();
        closeHttpClient();
    }

    /** Java 21's HttpClient is AutoCloseable; Java 17's is not. */
    private void closeHttpClient() {
        try {
            HttpClient.class.getMethod("close").invoke(http);
        } catch (Throwable ignored) {
            // Running on Java 17: shutting down the executor is enough.
        }
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
