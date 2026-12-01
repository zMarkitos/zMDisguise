package dev.zm.disguise.util;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Platform-independent text formatting shared by the Bukkit and Velocity sides.
 */
public final class Text {

    private static final Pattern HEX_PATTERN = Pattern.compile("&#([A-Fa-f0-9]{6})");
    private static final Pattern LEGACY_PATTERN = Pattern.compile("[&§]([0-9a-fk-orA-FK-OR])");
    private static final int CACHE_MAX = 2048;
    private static final Map<String, Component> CACHE = new ConcurrentHashMap<>();

    private Text() {
    }

    public static Component colorize(String raw) {
        if (raw == null) return Component.empty();

        String value = HEX_PATTERN.matcher(raw).replaceAll("<#$1>");
        Matcher legacy = LEGACY_PATTERN.matcher(value);
        StringBuilder builder = new StringBuilder();
        while (legacy.find()) {
            String tag = switch (legacy.group(1).toLowerCase()) {
                case "0" -> "<black>";
                case "1" -> "<dark_blue>";
                case "2" -> "<dark_green>";
                case "3" -> "<dark_aqua>";
                case "4" -> "<dark_red>";
                case "5" -> "<dark_purple>";
                case "6" -> "<gold>";
                case "7" -> "<gray>";
                case "8" -> "<dark_gray>";
                case "9" -> "<blue>";
                case "a" -> "<green>";
                case "b" -> "<aqua>";
                case "c" -> "<red>";
                case "d" -> "<light_purple>";
                case "e" -> "<yellow>";
                case "f" -> "<white>";
                case "k" -> "<obfuscated>";
                case "l" -> "<bold>";
                case "m" -> "<strikethrough>";
                case "n" -> "<underlined>";
                case "o" -> "<italic>";
                case "r" -> "<reset>";
                default -> "";
            };
            legacy.appendReplacement(builder, tag);
        }
        legacy.appendTail(builder);

        return MiniMessage.miniMessage().deserialize(builder.toString());
    }

    public static Component colorizeCached(String raw) {
        if (raw == null) return Component.empty();
        Component cached = CACHE.get(raw);
        if (cached != null) return cached;

        Component component = colorize(raw);
        if (CACHE.size() >= CACHE_MAX) {
            Iterator<String> keys = CACHE.keySet().iterator();
            if (keys.hasNext()) CACHE.remove(keys.next());
        }
        CACHE.put(raw, component);
        return component;
    }

    public static String escapeTags(String input) {
        return input == null ? "" : MiniMessage.miniMessage().escapeTags(input);
    }

    public static void clearCache() {
        CACHE.clear();
    }
}
