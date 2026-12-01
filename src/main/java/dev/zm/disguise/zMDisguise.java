package dev.zm.disguise;

import dev.zm.disguise.api.DisguiseAPI;
import dev.zm.disguise.command.DisguiseCommand;
import dev.zm.disguise.command.UnDisguiseCommand;
import dev.zm.disguise.command.ZMDisguiseCommand;
import dev.zm.disguise.config.MessageManager;
import dev.zm.disguise.config.SettingsManager;
import dev.zm.disguise.listener.ChatListener;
import dev.zm.disguise.listener.MenuClickListener;
import dev.zm.disguise.listener.PlayerJoinListener;
import dev.zm.disguise.listener.PlayerQuitListener;
import dev.zm.disguise.manager.AccountManager;
import dev.zm.disguise.manager.ChatInputManager;
import dev.zm.disguise.manager.DisguiseManager;
import dev.zm.disguise.manager.HookManager;
import dev.zm.disguise.manager.RefreshManager;
import dev.zm.disguise.manager.SkinManager;
import dev.zm.disguise.manager.VelocityManager;
import dev.zm.disguise.scheduler.SchedulerAdapter;
import dev.zm.disguise.scheduler.SchedulerAdapterFactory;
import dev.zm.disguise.storage.StorageService;
import dev.zm.disguise.storage.YamlStorage;
import dev.zm.disguise.task.ActionBarTask;
import dev.zm.disguise.task.BossBarTask;
import dev.zm.disguise.util.UpdateChecker;
import org.bukkit.Bukkit;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import org.bstats.bukkit.Metrics;

public class zMDisguise extends JavaPlugin {

    private static zMDisguise instance;

    private SettingsManager settingsManager;
    private MessageManager messageManager;
    private HookManager hookManager;
    private StorageService storageService;
    private DisguiseManager disguiseManager;
    private SkinManager skinManager;
    private AccountManager accountManager;
    private ChatInputManager chatInputManager;
    private RefreshManager refreshManager;
    private BossBarTask bossBarTask;
    private ActionBarTask actionBarTask;
    private UpdateChecker updateChecker;
    private SchedulerAdapter schedulerAdapter;
    private VelocityManager velocityManager;
    private Metrics metrics;

    private SchedulerAdapter.TaskHandle bossBarHandle;
    private SchedulerAdapter.TaskHandle actionBarHandle;
    private SchedulerAdapter.TaskHandle cleanupHandle;

    @Override
    public void onEnable() {
        long startTime = System.currentTimeMillis();
        instance = this;

        schedulerAdapter = SchedulerAdapterFactory.create();

        settingsManager = new SettingsManager(this);
        messageManager = new MessageManager(this);

        storageService = new YamlStorage(this);
        storageService.initialize();

        hookManager = new HookManager(this);
        skinManager = hookManager.getSkinManager();

        refreshManager = new RefreshManager(this);
        disguiseManager = new DisguiseManager(this, skinManager, refreshManager);
        accountManager = new AccountManager(this);
        chatInputManager = new ChatInputManager(this);

        velocityManager = new VelocityManager(this);
        velocityManager.register();

        metrics = new Metrics(this, 33747);
        metrics.addCustomChart(new org.bstats.charts.SimplePie("platform",
                () -> SchedulerAdapterFactory.isFolia() ? "Folia" : "Paper"));
        metrics.addCustomChart(new org.bstats.charts.SimplePie("keep_on_relog",
                () -> settingsManager.keepDisguiseOnRelog() ? "Enabled" : "Disabled"));

        ZMDisguiseCommand zmdCmd = new ZMDisguiseCommand(this);
        getCommand("zmdisguise").setExecutor(zmdCmd);
        getCommand("zmdisguise").setTabCompleter(zmdCmd);

        DisguiseCommand dCmd = new DisguiseCommand(this);
        getCommand("disguise").setExecutor(dCmd);
        getCommand("disguise").setTabCompleter(dCmd);

        UnDisguiseCommand undCmd = new UnDisguiseCommand(this);
        getCommand("undisguise").setExecutor(undCmd);
        getCommand("undisguise").setTabCompleter(undCmd);

        getServer().getPluginManager().registerEvents(new PlayerJoinListener(this), this);
        getServer().getPluginManager().registerEvents(new PlayerQuitListener(this), this);
        getServer().getPluginManager().registerEvents(new ChatListener(this), this);
        getServer().getPluginManager().registerEvents(new MenuClickListener(this), this);

        bossBarTask = new BossBarTask(this);
        actionBarTask = new ActionBarTask(this);
        bossBarHandle = schedulerAdapter.runTaskTimer(this, bossBarTask::run, 20L,
                settingsManager.getBossBarInterval());
        actionBarHandle = schedulerAdapter.runTaskTimer(this, actionBarTask::run, 20L,
                settingsManager.getActionBarInterval());

        cleanupHandle = schedulerAdapter.runTaskTimerAsync(this, () -> {
            skinManager.cleanup();
            accountManager.getDirectory();
        }, 100L, 20L * 60L * 5L);
        schedulerAdapter.runTaskAsync(this, accountManager::refreshDirectory);

        DisguiseAPI.init(this);

        updateChecker = new UpdateChecker(this, 136779);
        updateChecker.fetch();

        printStartupMessage(System.currentTimeMillis() - startTime);
    }

    @Override
    public void onDisable() {
        long startTime = System.currentTimeMillis();

        cancel(bossBarHandle);
        cancel(actionBarHandle);
        cancel(cleanupHandle);
        if (bossBarTask != null) bossBarTask.clear();
        if (chatInputManager != null) chatInputManager.clear();
        if (refreshManager != null) refreshManager.clear();

        if (settingsManager != null && disguiseManager != null) {
            boolean network = settingsManager.isNetworkMode();
            boolean keep = settingsManager.keepDisguiseOnRelog();
            for (org.bukkit.entity.Player player : getServer().getOnlinePlayers()) {
                boolean disguised = disguiseManager.isDisguised(player);

                if (disguised && !network) {
                    if (keep) {
                        storageService.save(player.getUniqueId(), disguiseManager.getDisguise(player));
                    } else {
                        storageService.delete(player.getUniqueId());
                    }
                }

                // Restore even when no active entry remains: an undisguise may
                // have been waiting for its deferred entity task when the
                // plugin was disabled.
                com.destroystokyo.paper.profile.PlayerProfile original =
                        disguiseManager.getOriginalProfile(player);
                if (original != null) {
                    try {
                        player.setPlayerProfile(original);
                    } catch (Throwable ignored) {
                    }
                }
                if (hookManager != null && hookManager.getLuckPermsManager() != null) {
                    hookManager.getLuckPermsManager().restoreTransientIdentity(player);
                }
            }
        }

        if (velocityManager != null) velocityManager.unregister();
        if (skinManager != null) skinManager.shutdown();
        if (accountManager != null) accountManager.shutdown();
        if (storageService != null) storageService.close();

        MessageManager.clearCache();
        if (disguiseManager != null) disguiseManager.clear();
        instance = null;

        printShutdownMessage(System.currentTimeMillis() - startTime);
    }

    private static void cancel(SchedulerAdapter.TaskHandle handle) {
        if (handle != null) handle.cancel();
    }

    public void restartDisplayTasks() {
        cancel(bossBarHandle);
        cancel(actionBarHandle);
        if (bossBarTask == null) bossBarTask = new BossBarTask(this);
        if (actionBarTask == null) actionBarTask = new ActionBarTask(this);
        bossBarHandle = schedulerAdapter.runTaskTimer(this, bossBarTask::run, 20L,
                settingsManager.getBossBarInterval());
        actionBarHandle = schedulerAdapter.runTaskTimer(this, actionBarTask::run, 20L,
                settingsManager.getActionBarInterval());
    }

    public void reloadConfiguration() {
        settingsManager.reload();
        messageManager.load();
        restartDisplayTasks();
        velocityManager.reloadSettings();
        accountManager.refreshDirectory();
    }

    private void printStartupMessage(long ms) {
        ConsoleCommandSender c = Bukkit.getConsoleSender();
        String version = getDescription().getVersion();
        String author = getDescription().getAuthors().isEmpty() ? "zMarkitos_"
                : getDescription().getAuthors().get(0);
        String lp = hookManager.hasLuckPerms() ? "<color:#2ECC71>Hooked" : "<color:#E74C3C>Not found";
        String papi = hookManager.hasPlaceholderAPI() ? "<color:#2ECC71>Hooked" : "<color:#E74C3C>Not found";
        String sr = hookManager.hasSkinsRestorer() ? "<color:#2ECC71>Hooked" : "<color:#E74C3C>Not found";
        String keep = settingsManager.keepDisguiseOnRelog() ? "<color:#2ECC71>Enabled" : "<color:#E74C3C>Disabled";
        String platform = SchedulerAdapterFactory.isFolia() ? "<color:#2ECC71>Folia" : "<color:#6C8EBF>Paper";

        c.sendMessage(mm("<dark_gray>──────────────────────────────────────────"));
        c.sendMessage(mm("<gradient:#00D76B:#00FF7F><b>zMDisguise</b></gradient> <gray>v" + version
                + " <dark_gray>by <white>" + author));
        c.sendMessage(mm(""));
        c.sendMessage(mm("  <dark_gray>• <gray>Platform:         " + platform));
        c.sendMessage(mm("  <dark_gray>• <gray>LuckPerms:        " + lp));
        c.sendMessage(mm("  <dark_gray>• <gray>PlaceholderAPI:   " + papi));
        c.sendMessage(mm("  <dark_gray>• <gray>SkinsRestorer:    " + sr));
        c.sendMessage(mm("  <dark_gray>• <gray>Keep on relog:    " + keep));
        c.sendMessage(mm("  <dark_gray>• <gray>Velocity channel: <color:#2ECC71>Registered"));
        c.sendMessage(mm(""));
        c.sendMessage(mm("<color:#2ECC71>✔ <white>Plugin enabled successfully <gray>(" + ms + "ms)"));
        c.sendMessage(mm("<dark_gray>──────────────────────────────────────────"));
    }

    private void printShutdownMessage(long ms) {
        ConsoleCommandSender c = Bukkit.getConsoleSender();
        String version = getDescription().getVersion();
        c.sendMessage(mm("<dark_gray>──────────────────────────────────────────"));
        c.sendMessage(mm("<gradient:#00D76B:#00FF7F><b>zMDisguise</b></gradient> <gray>v" + version
                + " <dark_gray>is shutting down..."));
        c.sendMessage(mm("<color:#E74C3C>✗ <white>Plugin disabled successfully <gray>(" + ms + "ms)"));
        c.sendMessage(mm("<dark_gray>──────────────────────────────────────────"));
    }

    private static net.kyori.adventure.text.Component mm(String s) {
        return net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().deserialize(s);
    }

    public static zMDisguise getInstance() {
        return instance;
    }

    public SettingsManager getSettingsManager() {
        return settingsManager;
    }

    public MessageManager getMessageManager() {
        return messageManager;
    }

    public HookManager getHookManager() {
        return hookManager;
    }

    public DisguiseManager getDisguiseManager() {
        return disguiseManager;
    }

    public SkinManager getSkinManager() {
        return skinManager;
    }

    public AccountManager getAccountManager() {
        return accountManager;
    }

    public ChatInputManager getChatInputManager() {
        return chatInputManager;
    }

    public RefreshManager getRefreshManager() {
        return refreshManager;
    }

    public UpdateChecker getUpdateChecker() {
        return updateChecker;
    }

    public StorageService getStorageService() {
        return storageService;
    }

    public BossBarTask getBossBarTask() {
        return bossBarTask;
    }

    public SchedulerAdapter getScheduler() {
        return schedulerAdapter;
    }

    public VelocityManager getVelocityManager() {
        return velocityManager;
    }
}
