package dev.zm.disguise.util;

import dev.zm.disguise.zMDisguise;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;

public class UpdateChecker {

    private final zMDisguise plugin;
    private final int resourceId;
    private volatile boolean updateAvailable = false;
    private volatile String latestVersion = "";
    private static final String RESOURCE_SLUG = "zmdisguise-advanced-player-disguise-system";
    private static final int TIMEOUT_MS = 5000;

    public UpdateChecker(zMDisguise plugin, int resourceId) {
        this.plugin = plugin;
        this.resourceId = resourceId;
    }

    public void fetch() {
        plugin.getScheduler().runTaskAsync(plugin, () -> {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) URI.create(
                        "https://api.spigotmc.org/legacy/update.php?resource=" + this.resourceId)
                        .toURL().openConnection();
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setRequestProperty("User-Agent", "zMDisguise/1.1 (update check)");
                connection.setInstanceFollowRedirects(true);
                if (connection.getResponseCode() != 200) return;

                try (InputStream inputStream = connection.getInputStream();
                        Scanner scanner = new Scanner(inputStream, StandardCharsets.UTF_8)) {
                    if (!scanner.hasNext()) return;
                    String remote = scanner.next().trim();
                    if (remote.isEmpty()) return;
                    this.latestVersion = remote;
                    String currentVersion = plugin.getDescription().getVersion();
                    if (!currentVersion.equalsIgnoreCase(remote)) {
                        this.updateAvailable = true;
                        plugin.getLogger().info(
                                "A new update for zMDisguise is available! Version: " + remote);
                        plugin.getLogger().info(
                                "Download it at: https://www.spigotmc.org/resources/" + this.resourceId);
                    }
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Could not check for updates: " + e.getMessage());
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
    }

    public boolean isUpdateAvailable() {
        return updateAvailable;
    }

    public String getLatestVersion() {
        return latestVersion;
    }

    public String getResourceUrl() {
        return "https://www.spigotmc.org/resources/" + RESOURCE_SLUG + "." + resourceId + "/";
    }
}
