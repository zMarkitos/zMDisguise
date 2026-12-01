package dev.zm.disguise.util;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import dev.zm.disguise.model.SkinData;
import org.bukkit.Bukkit;

import java.util.HashSet;
import java.util.UUID;

/**
 * Defensive helpers around Paper's mutable {@link PlayerProfile}.
 */
public final class ProfileUtils {

    private ProfileUtils() {
    }

    /**
     * Creates an independent copy. Paper may return a live profile from
     * {@code Player#getPlayerProfile()}, so keeping a reference is unsafe when
     * we later mutate the player's profile.
     */
    public static PlayerProfile copy(PlayerProfile source) {
        if (source == null) return null;
        PlayerProfile copy = Bukkit.createProfile(source.getId(), source.getName());
        try {
            copy.setProperties(new HashSet<>(source.getProperties()));
        } catch (Throwable ignored) {
        }
        return copy;
    }

    public static PlayerProfile copy(PlayerProfile source, UUID fallbackId, String fallbackName) {
        PlayerProfile copy = copy(source);
        if (copy == null) {
            copy = Bukkit.createProfile(fallbackId != null ? fallbackId : UUID.randomUUID(), fallbackName);
        }
        return copy;
    }

    public static SkinData extractSkin(PlayerProfile profile) {
        if (profile == null) return SkinData.EMPTY;
        for (ProfileProperty property : profile.getProperties()) {
            if ("textures".equals(property.getName()) && property.getValue() != null
                    && !property.getValue().isEmpty()) {
                return new SkinData(property.getValue(), property.getSignature(), "profile");
            }
        }
        return SkinData.EMPTY;
    }

    public static void applySkin(PlayerProfile profile, SkinData skin) {
        if (profile == null || skin == null || !skin.isPresent()) return;
        try {
            profile.getProperties().removeIf(p -> "textures".equals(p.getName()));
        } catch (Throwable ignored) {
        }
        profile.setProperty(new ProfileProperty("textures", skin.getValue(),
                skin.getSignature().isEmpty() ? null : skin.getSignature()));
    }

    public static void setName(PlayerProfile profile, String name) {
        if (profile != null && name != null && !name.isEmpty()) {
            profile.setName(name);
        }
    }
}
