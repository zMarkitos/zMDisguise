package dev.zm.disguise.model;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class DisguiseProfile {
    private final UUID playerUuid;
    private String name;
    private String skin;
    private String prefix;
    private String suffix;
    private String primaryGroup;
    private List<String> groups = new ArrayList<>();
    private long disguisedAt = System.currentTimeMillis();

    /** Real account whose identity is being copied (may be null for legacy saves). */
    private UUID targetUuid;
    /** Cached texture payload so relogs do not need another Mojang request. */
    private String textureValue;
    private String textureSignature;
    /** True when this profile arrived from the proxy (prevents message loops). */
    private transient boolean proxySourced;

    public DisguiseProfile(UUID playerUuid) {
        this.playerUuid = playerUuid;
    }

    public UUID getPlayerUuid() {
        return playerUuid;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getSkin() {
        return skin;
    }

    public void setSkin(String skin) {
        this.skin = skin;
    }

    public String getPrefix() {
        return prefix;
    }

    public void setPrefix(String prefix) {
        this.prefix = prefix;
    }

    public String getSuffix() {
        return suffix;
    }

    public void setSuffix(String suffix) {
        this.suffix = suffix;
    }

    public String getPrimaryGroup() {
        return primaryGroup;
    }

    public void setPrimaryGroup(String primaryGroup) {
        this.primaryGroup = primaryGroup;
    }

    public List<String> getGroups() {
        return groups;
    }

    public void setGroups(List<String> groups) {
        this.groups = groups != null ? new ArrayList<>(groups) : new ArrayList<>();
    }

    public void addGroup(String group) {
        if (group != null && !groups.contains(group)) {
            groups.add(group);
        }
    }

    public long getDisguisedAt() {
        return disguisedAt;
    }

    public void setDisguisedAt(long disguisedAt) {
        this.disguisedAt = disguisedAt;
    }

    public UUID getTargetUuid() {
        return targetUuid;
    }

    public void setTargetUuid(UUID targetUuid) {
        this.targetUuid = targetUuid;
    }

    public String getTextureValue() {
        return textureValue;
    }

    public void setTextureValue(String textureValue) {
        this.textureValue = textureValue;
    }

    public String getTextureSignature() {
        return textureSignature;
    }

    public void setTextureSignature(String textureSignature) {
        this.textureSignature = textureSignature;
    }

    public void setSkinData(SkinData data) {
        if (data != null && data.isPresent()) {
            this.textureValue = data.getValue();
            this.textureSignature = data.getSignature();
        }
    }

    public SkinData getSkinData() {
        if (textureValue != null && !textureValue.isEmpty()) {
            return new SkinData(textureValue, textureSignature, "profile");
        }
        return SkinData.EMPTY;
    }

    public boolean isProxySourced() {
        return proxySourced;
    }

    public void setProxySourced(boolean proxySourced) {
        this.proxySourced = proxySourced;
    }

    public DisguiseProfile copy() {
        DisguiseProfile copy = new DisguiseProfile(playerUuid);
        copy.name = name;
        copy.skin = skin;
        copy.prefix = prefix;
        copy.suffix = suffix;
        copy.primaryGroup = primaryGroup;
        copy.groups = new ArrayList<>(groups);
        copy.disguisedAt = disguisedAt;
        copy.targetUuid = targetUuid;
        copy.textureValue = textureValue;
        copy.textureSignature = textureSignature;
        copy.proxySourced = proxySourced;
        return copy;
    }
}
