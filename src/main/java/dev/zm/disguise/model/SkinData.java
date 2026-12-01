package dev.zm.disguise.model;

import java.util.Objects;

/**
 * Immutable texture payload used to build a fake {@code GameProfile}.
 *
 * The signature is optional: unsigned textures are accepted by modern
 * clients, but signed ones are preferred because they are validated by the
 * client and by other plugins that inspect the profile.
 */
public final class SkinData {

    public static final SkinData EMPTY = new SkinData("", "", "none");

    private final String value;
    private final String signature;
    private final String source;

    public SkinData(String value, String signature, String source) {
        this.value = value == null ? "" : value;
        this.signature = signature == null ? "" : signature;
        this.source = source == null ? "unknown" : source;
    }

    public String getValue() {
        return value;
    }

    public String getSignature() {
        return signature;
    }

    public String getSource() {
        return source;
    }

    public boolean isPresent() {
        return !value.isEmpty();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SkinData other)) return false;
        return value.equals(other.value) && signature.equals(other.signature);
    }

    @Override
    public int hashCode() {
        return Objects.hash(value, signature);
    }

    @Override
    public String toString() {
        return "SkinData{source='" + source + "', present=" + isPresent() + "}";
    }
}
