package dev.zm.disguise.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Safe, idempotent YAML migration helper.
 *
 * <p>Only missing keys are copied from the bundled defaults; every value that
 * already exists in the user's file is preserved. The migration is written to
 * a temporary file, validated, and only then atomically moved over the target.
 * A timestamped backup is created before the first write. If anything fails,
 * the original file is left untouched (or restored from the backup).</p>
 */
public final class YamlMigrator {

    public enum Status {
        SKIPPED,
        MIGRATED,
        FAILED
    }

    public record Result(Status status, File backup, String detail) {
    }

    private static final DateTimeFormatter BACKUP_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private YamlMigrator() {
    }

    /**
     * Migrates a YAML file to {@code targetVersion}.
     *
     * @param target        file to migrate (never modified on failure)
     * @param defaults      bundled defaults for the same file
     * @param targetVersion version written into {@code versionKey}
     * @param versionKey    e.g. {@code config-version}
     */
    public static Result migrate(File target, InputStream defaults, int targetVersion,
            String versionKey, Logger logger, String label) {
        if (target == null || !target.exists() || !target.isFile()) {
            return new Result(Status.SKIPPED, null, "file does not exist");
        }
        if (defaults == null) {
            logger.warning("[Migration] No bundled defaults for " + label + "; skipping.");
            return new Result(Status.SKIPPED, null, "missing defaults");
        }
        if (!validateSyntax(target, logger, label)) {
            // Never rewrite a file we cannot parse: it may contain user data
            // that a lossy parser would silently destroy.
            logger.warning("[Migration] " + label + " is not valid YAML; leaving it untouched.");
            return new Result(Status.FAILED, null, "invalid original YAML");
        }

        YamlConfiguration user;
        try {
            user = YamlConfiguration.loadConfiguration(target);
        } catch (Throwable t) {
            logger.warning("[Migration] Could not load " + label + ": " + t.getMessage());
            return new Result(Status.FAILED, null, "load failed");
        }

        YamlConfiguration bundled;
        try {
            bundled = YamlConfiguration.loadConfiguration(
                    new java.io.InputStreamReader(defaults, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable t) {
            logger.warning("[Migration] Could not read bundled defaults for " + label + ": " + t.getMessage());
            return new Result(Status.FAILED, null, "defaults failed");
        }

        int currentVersion = user.getInt(versionKey, 0);
        if (currentVersion > targetVersion) {
            logger.warning("[Migration] " + label + " has version " + currentVersion
                    + ", newer than this plugin supports (" + targetVersion + "); not touching it.");
            return new Result(Status.SKIPPED, null, "newer version");
        }
        if (currentVersion == targetVersion) {
            // Same version but a newer build may have added keys (for example
            // new GUI/search messages or performance options). Fill only the
            // missing keys, preserving every user value. If nothing is missing
            // we do not create a backup or touch the file at all.
            boolean changed;
            try {
                changed = copyMissing(user, bundled, "", logger, label);
            } catch (Throwable t) {
                logger.warning("[Migration] Could not inspect " + label + ": " + t.getMessage());
                return new Result(Status.FAILED, null, "inspect failed");
            }
            if (!changed) {
                return new Result(Status.SKIPPED, null, "already at version " + targetVersion);
            }
            logger.info("[Migration] " + label + " is missing new keys; completing it without "
                    + "changing existing values.");
        }

        File backup;
        try {
            backup = createBackup(target);
        } catch (IOException e) {
            logger.warning("[Migration] Could not back up " + label + ": " + e.getMessage()
                    + "; migration aborted to protect the original.");
            return new Result(Status.FAILED, null, "backup failed");
        }

        try {
            if (currentVersion != targetVersion) {
                copyMissing(user, bundled, "", logger, label);
                user.set(versionKey, targetVersion);
            }

            File temp = new File(target.getParentFile(), target.getName() + ".tmp");
            user.save(temp);

            if (!validateSyntax(temp, logger, label + " (temporary)")) {
                deleteQuietly(temp);
                logger.warning("[Migration] Generated " + label + " is invalid; original kept at "
                        + backup.getAbsolutePath());
                return new Result(Status.FAILED, backup, "generated file invalid");
            }

            YamlConfiguration check = YamlConfiguration.loadConfiguration(temp);
            if (check.getInt(versionKey, -1) != targetVersion) {
                deleteQuietly(temp);
                logger.warning("[Migration] Generated " + label + " has the wrong version; original kept at "
                        + backup.getAbsolutePath());
                return new Result(Status.FAILED, backup, "version check failed");
            }

            moveIntoPlace(temp.toPath(), target.toPath());

            // Final read-back check. If it fails, put the backup back.
            YamlConfiguration verify = YamlConfiguration.loadConfiguration(target);
            if (verify.getInt(versionKey, -1) != targetVersion) {
                restore(target, backup, logger, label);
                return new Result(Status.FAILED, backup, "verification failed");
            }

            if (currentVersion == targetVersion) {
                logger.info("[Migration] " + label + " added missing keys for version "
                        + targetVersion + " (backup: " + backup.getName() + ").");
            } else {
                logger.info("[Migration] " + label + " migrated from version " + currentVersion
                        + " to " + targetVersion + " (backup: " + backup.getName() + ").");
            }
            return new Result(Status.MIGRATED, backup, "ok");
        } catch (Throwable t) {
            logger.warning("[Migration] Could not migrate " + label + ": " + t.getMessage()
                    + "; original kept at " + backup.getAbsolutePath());
            return new Result(Status.FAILED, backup, "write failed");
        }
    }

    /**
     * Copies keys that are missing from {@code user}. Existing values are
     * never replaced, so user translations and preferences win.
     *
     * @return {@code true} when at least one key was added
     */
    private static boolean copyMissing(ConfigurationSection user, ConfigurationSection defaults,
            String prefix, Logger logger, String label) {
        boolean changed = false;
        for (String key : defaults.getKeys(false)) {
            // Both sections are at the same depth here, so the key is
            // relative; prefix is only used for diagnostics and comments are
            // read relative to the section they belong to.
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            Object defaultValue = defaults.get(key);
            Object current = user.get(key, null);

            if (defaultValue instanceof ConfigurationSection defaultSection) {
                if (current == null) {
                    ConfigurationSection created = user.createSection(key);
                    changed = true;
                    copyComments(defaults, user, key);
                    if (copyMissing(created, defaultSection, path, logger, label)) {
                        changed = true;
                    }
                } else if (current instanceof ConfigurationSection currentSection) {
                    if (copyMissing(currentSection, defaultSection, path, logger, label)) {
                        changed = true;
                    }
                } else {
                    logger.warning("[Migration] " + label + ": key '" + path
                            + "' has an incompatible type; keeping the user's value.");
                }
                continue;
            }

            if (!user.contains(key, true)) {
                user.set(key, copyValue(defaultValue));
                copyComments(defaults, user, key);
                changed = true;
            }
        }
        return changed;
    }

    private static Object copyValue(Object value) {
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return value;
    }

    private static void copyComments(ConfigurationSection from, ConfigurationSection to, String path) {
        try {
            List<String> comments = from.getComments(path);
            if (!comments.isEmpty()) {
                to.setComments(path, new ArrayList<>(comments));
            }
            List<String> inline = from.getInlineComments(path);
            if (!inline.isEmpty()) {
                to.setInlineComments(path, new ArrayList<>(inline));
            }
        } catch (Throwable ignored) {
            // Comment support differs between server versions; values are
            // what matter, so a comment failure must never block migration.
        }
    }

    private static boolean validateSyntax(File file, Logger logger, String label) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setCodePointLimit(2_000_000);
        // Defensive limits against malformed or malicious YAML files (alias
        // bombs / recursive structures). Everything is read with
        // SafeConstructor, so no arbitrary classes are instantiated.
        options.setMaxAliasesForCollections(50);
        options.setAllowRecursiveKeys(false);
        try (InputStream input = Files.newInputStream(file.toPath())) {
            new Yaml(new SafeConstructor(options)).load(input);
            return true;
        } catch (Throwable t) {
            logger.warning("[Migration] YAML error in " + label + ": " + t.getMessage());
            return false;
        }
    }

    private static File createBackup(File target) throws IOException {
        String stamp = LocalDateTime.now().format(BACKUP_STAMP);
        File backup = new File(target.getParentFile(), target.getName() + ".bak-" + stamp);
        int suffix = 1;
        while (backup.exists()) {
            backup = new File(target.getParentFile(),
                    target.getName() + ".bak-" + stamp + "-" + suffix++);
        }
        Files.copy(target.toPath(), backup.toPath());
        return backup;
    }

    private static void moveIntoPlace(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFailure) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void restore(File target, File backup, Logger logger, String label) {
        try {
            Files.copy(backup.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            logger.warning("[Migration] Restored " + label + " from " + backup.getName() + ".");
        } catch (IOException e) {
            logger.severe("[Migration] CRITICAL: could not restore " + label
                    + " from " + backup.getAbsolutePath() + ": " + e.getMessage());
        }
    }

    private static void deleteQuietly(File file) {
        try {
            if (file != null && file.exists()) Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
        }
    }
}
