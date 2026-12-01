package dev.zm.disguise.command;

import dev.zm.disguise.manager.DisguiseManager;
import dev.zm.disguise.gui.MainMenu;
import dev.zm.disguise.manager.LuckPermsManager;
import dev.zm.disguise.model.DisguiseProfile;
import dev.zm.disguise.model.SkinData;
import dev.zm.disguise.zMDisguise;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

public class DisguiseCommand implements CommandExecutor, TabCompleter {

    private static final String NAME_PATTERN = "[a-zA-Z0-9_]{3,16}";
    private static final String SAVE_PATTERN = "[a-zA-Z0-9_]{3,16}";

    private final zMDisguise plugin;

    public DisguiseCommand(zMDisguise plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
            @NotNull String label, @NotNull String[] args) {

        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(plugin.getMessageManager().get("messages.only-players"));
                return true;
            }
            if (!player.hasPermission(plugin.getSettingsManager().getPermissionUse())) {
                player.sendMessage(plugin.getMessageManager().get("messages.no-permission"));
                return true;
            }
            new MainMenu(plugin).open(player);
            return true;
        }

        if (args[0].equalsIgnoreCase("save")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(plugin.getMessageManager().get("messages.only-players"));
                return true;
            }
            return handleSave(player, args);
        }

        return handleDisguise(sender, args);
    }

    private boolean handleSave(Player player, String[] args) {
        if (!player.hasPermission(plugin.getSettingsManager().getPermissionUse())) {
            player.sendMessage(plugin.getMessageManager().get("messages.no-permission"));
            return true;
        }
        if (args.length < 2) {
            player.sendMessage(plugin.getMessageManager().get("messages.usage-save"));
            return true;
        }
        if (!plugin.getDisguiseManager().isDisguised(player)) {
            player.sendMessage(plugin.getMessageManager().get("messages.must-be-disguised"));
            return true;
        }
        String saveName = args[1];
        if (!saveName.matches(SAVE_PATTERN)) {
            player.sendMessage(plugin.getMessageManager().get("messages.invalid-name"));
            return true;
        }
        DisguiseProfile active = plugin.getDisguiseManager().getDisguise(player);
        if (active == null) {
            player.sendMessage(plugin.getMessageManager().get("messages.must-be-disguised"));
            return true;
        }
        java.util.Map<String, DisguiseProfile> saved = plugin.getStorageService()
                .getSavedProfiles(player.getUniqueId());
        boolean replacing = saved.keySet().stream().anyMatch(k -> k.equalsIgnoreCase(saveName));
        if (!replacing && saved.size() >= plugin.getSettingsManager().getMaxSavedDisguises()) {
            player.sendMessage(plugin.getMessageManager().get("messages.saved-limit"));
            return true;
        }
        plugin.getStorageService().saveSavedProfile(player.getUniqueId(), saveName, active);
        // Message is safe on the player's thread; storage is in-memory + async.
        player.sendMessage(plugin.getMessageManager().get("messages.saved-success", "name", saveName));
        return true;
    }

    private boolean handleDisguise(CommandSender sender, String[] args) {
        if (args.length < 2) {
            if (sender instanceof Player player
                    && !player.hasPermission(plugin.getSettingsManager().getPermissionAdmin())) {
                sender.sendMessage(plugin.getMessageManager().get("messages.no-permission"));
                return true;
            }
            for (net.kyori.adventure.text.Component line : plugin.getMessageManager().getList("messages.help")) {
                sender.sendMessage(line);
            }
            return true;
        }

        String targetName = args[0];
        String fakeName = args[1];

        DisguiseManager disguiseManager = plugin.getDisguiseManager();

        // Check the cheap permission path before resolving, so a regular
        // player cannot use response differences to probe for online names.
        boolean isPlayerSender = sender instanceof Player;
        Player senderPlayer = isPlayerSender ? (Player) sender : null;
        if (senderPlayer != null
                && !senderPlayer.hasPermission(plugin.getSettingsManager().getPermissionAdmin())) {
            String real = disguiseManager.getRealName(senderPlayer);
            DisguiseProfile current = disguiseManager.getDisguise(senderPlayer);
            String fake = current != null ? current.getName() : null;
            boolean targetsSelf = targetName.equalsIgnoreCase(real)
                    || targetName.equalsIgnoreCase(senderPlayer.getName())
                    || (fake != null && targetName.equalsIgnoreCase(fake));
            if (!targetsSelf) {
                sender.sendMessage(plugin.getMessageManager().get("messages.no-permission"));
                return true;
            }
        }

        Player target = disguiseManager.resolve(targetName);
        if (target == null) {
            sender.sendMessage(plugin.getMessageManager().get("messages.target-not-online", "name", targetName));
            return true;
        }

        boolean disguisingSelf = senderPlayer != null
                && senderPlayer.getUniqueId().equals(target.getUniqueId());

        if (!disguisingSelf && senderPlayer != null
                && !sender.hasPermission(plugin.getSettingsManager().getPermissionAdmin())) {
            sender.sendMessage(plugin.getMessageManager().get("messages.no-permission"));
            return true;
        }

        if (disguisingSelf && !sender.hasPermission(plugin.getSettingsManager().getPermissionUse())) {
            sender.sendMessage(plugin.getMessageManager().get("messages.no-permission"));
            return true;
        }

        if (!fakeName.matches(NAME_PATTERN)) {
            sender.sendMessage(plugin.getMessageManager().get("messages.invalid-name"));
            return true;
        }

        if (disguiseManager.isNameTaken(fakeName, target)) {
            sender.sendMessage(plugin.getMessageManager().get("messages.name-taken", "name", fakeName));
            return true;
        }
        if (plugin.getSettingsManager().blockOnlineTargets() && plugin.getAccountManager().isOnline(fakeName)
                && !fakeName.equalsIgnoreCase(disguiseManager.getRealName(target))) {
            sender.sendMessage(plugin.getMessageManager().get("messages.online-target", "name", fakeName));
            return true;
        }

        resolveAndBuild(sender, target, fakeName, disguisingSelf);
        return true;
    }

    private void resolveAndBuild(CommandSender sender, Player target, String fakeName, boolean disguisingSelf) {
        plugin.getAccountManager().resolve(fakeName).thenCompose(account -> {
            if (account.isEmpty() && plugin.getSettingsManager().requireExistingAccount()) {
                plugin.getScheduler().runEntityTask(plugin, target, () -> sender.sendMessage(
                        plugin.getMessageManager().get("messages.account-not-found", "name", fakeName)));
                return CompletableFuture.completedFuture(null);
            }

            UUID targetUuid = account.orElse(null);
            DisguiseProfile profile = new DisguiseProfile(target.getUniqueId());
            profile.setName(fakeName);
            profile.setSkin(fakeName);
            profile.setTargetUuid(targetUuid);

            LuckPermsManager lp = plugin.getHookManager().getLuckPermsManager();
            CompletableFuture<Void> lpFuture;
            if (lp != null && lp.isEnabled() && plugin.getSettingsManager().applyLuckPerms()
                    && targetUuid != null) {
                lpFuture = lp.getAllGroupsAsync(targetUuid).thenCompose(groups ->
                        lp.getPrimaryGroupAsync(targetUuid).thenAccept(primary -> {
                            if (groups != null && !groups.isEmpty()) profile.setGroups(groups);
                            if (primary != null && !primary.isEmpty()) {
                                profile.setPrimaryGroup(primary);
                                profile.setPrefix(lp.getPrefix(primary));
                                profile.setSuffix(lp.getSuffix(primary));
                            }
                        }));
            } else {
                lpFuture = CompletableFuture.completedFuture(null);
            }

            CompletableFuture<SkinData> skinFuture =
                    plugin.getSkinManager().resolveFresh(fakeName, targetUuid);
            return CompletableFuture.allOf(lpFuture.exceptionally(t -> null),
                            skinFuture.exceptionally(t -> SkinData.EMPTY))
                    .thenRun(() -> {
                        if (skinFuture.isDone() && !skinFuture.isCompletedExceptionally()) {
                            profile.setSkinData(skinFuture.join());
                        }
                        plugin.getScheduler().runEntityTask(plugin, target, () -> {
                            if (!target.isOnline()) return;
                            finalizeDisguise(sender, target, fakeName, profile, disguisingSelf);
                        });
                    });
        }).exceptionally(t -> {
            plugin.getScheduler().runEntityTask(plugin, target, () -> sender.sendMessage(
                    plugin.getMessageManager().get("messages.account-not-found", "name", fakeName)));
            return null;
        });
    }

    private void finalizeDisguise(CommandSender sender, Player target, String fakeName, DisguiseProfile profile,
            boolean disguisingSelf) {
        plugin.getDisguiseManager().applyDisguise(target, profile);

        if (disguisingSelf) {
            sender.sendMessage(plugin.getMessageManager().get(
                    "messages.disguised-success", "name", fakeName,
                    "prefix", profile.getPrefix() != null ? profile.getPrefix() : ""));
        } else {
            String realName = plugin.getDisguiseManager().getRealName(target);
            sender.sendMessage(plugin.getMessageManager().get(
                    "messages.disguised-other", "real_name", realName, "name", fakeName));
            target.sendMessage(plugin.getMessageManager().get(
                    "messages.disguised-success", "name", fakeName,
                    "prefix", profile.getPrefix() != null ? profile.getPrefix() : ""));
        }

        if (sender instanceof Player p) {
            notifyAdmins(p, target, fakeName);
        } else {
            notifyAdmins(null, target, fakeName);
        }
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
            @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player))
            return List.of();

        if (args.length == 1) {
            String partial = args[0].toLowerCase();
            List<String> options = new ArrayList<>();

            if (player.hasPermission(plugin.getSettingsManager().getPermissionUse())) {
                options.add("save");
            }
            if (player.hasPermission(plugin.getSettingsManager().getPermissionAdmin())) {
                Bukkit.getOnlinePlayers().stream()
                        .map(Player::getName)
                        .forEach(options::add);
            } else {
                options.add(player.getName());
            }

            return options.stream()
                    .filter(o -> o.toLowerCase().startsWith(partial))
                    .collect(Collectors.toList());
        }

        return List.of();
    }

    private void notifyAdmins(Player sender, Player target, String fakeName) {
        if (!plugin.getSettingsManager().notifyAdmins())
            return;
        String perm = plugin.getSettingsManager().getPermissionNotify();
        String realName = plugin.getDisguiseManager().getRealName(target);
        net.kyori.adventure.text.Component msg = plugin.getMessageManager().get(
                "messages.admin-notify", "real_name", realName, "name", fakeName);
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.hasPermission(perm) && !p.equals(sender)) {
                p.sendMessage(msg);
            }
        }
    }
}
