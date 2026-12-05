package io.github.lengsukq.opaldesk.daemon.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.DirectoryStream;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Predicate;

/** Pure JVM filesystem migration, shared by production and deterministic regression tests. */
final class StorageMigration {
    private static final String[] CONFIG_FILES = {
        "opaldesk_v2.conf", "opaldesk_profiles.conf", "opaldesk_app_counts.conf",
        "opaldesk_app_dpis.conf", "opaldesk_app_bounds.conf", "opaldesk_ime.conf",
        "opaldesk_input_bindings.json", "opaldesk_trusted_clients.conf",
        "opaldesk_trusted_peers.conf", "opaldesk_tls.p12", "opaldesk_tls_cert.p12"
    };
    private static final String[] BACKUP_FILES = {
        "opaldesk_ime_backup.conf", "opaldesk_compat_backup.conf", "opaldesk_audio_backup.conf",
        "opaldesk_ext_display_backup.conf", "opaldesk_ext_ime_policy_backup.conf",
        "opaldesk_blackout_backup.conf", "opaldesk_root_enhance_backup.conf"
    };

    private StorageMigration() {}

    static void pruneStaleStaging(Path directory, long beforeMillis, Predicate<Path> trusted) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path path : entries) {
                String name = path.getFileName().toString();
                if (!name.matches("opd_[0-9a-f]{16}\\.jar|opaldesk\\.[A-Za-z0-9]{6}|opaldesk\\.jar\\.new|opd_src\\.apk")) continue;
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !trusted.test(path)) continue;
                if (Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() < beforeMillis) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        System.err.println("OPALDESK_STORAGE_STALE_RETAINED " + name);
                    }
                }
            }
        }
    }

    /** Destination always wins. Conflicting legacy files are kept, never overwritten or deleted. */
    static void migrate(Path legacy, Path root, Predicate<Path> trusted) throws IOException {
        // Verify known persistent targets even after the initial migration.
        for (String name : CONFIG_FILES) validateTarget(root.resolve("config").resolve(name));
        for (String name : BACKUP_FILES) validateTarget(root.resolve("backup").resolve(name));
        Path marker = root.resolve(".layout-v1");
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Unsafe migration marker: " + marker);
            }
            return;
        }
        for (String name : CONFIG_FILES) migrateOne(legacy.resolve(name), root.resolve("config").resolve(name), trusted);
        for (String name : BACKUP_FILES) migrateOne(legacy.resolve(name), root.resolve("backup").resolve(name), trusted);
        // Previous log can still be consumed after upgrading via an old client.
        migrateOne(legacy.resolve("opaldesk.prev.log"), root.resolve("logs/opaldesk.prev.log"), trusted);
        AtomicFiles.writeAtomicUtf8(marker.toFile(), "1\n");
    }

    private static void validateTarget(Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Unsafe daemon file: " + target);
        }
    }

    private static void migrateOne(Path source, Path target, Predicate<Path> trusted) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Unsafe daemon file: " + target);
            }
            return;
        }
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || !trusted.test(source)) {
            System.err.println("OPALDESK_STORAGE_SKIP_UNTRUSTED " + source.getFileName());
            return;
        }
        String name = source.getFileName().toString();
        if ((name.equals("opaldesk_app_dpis.conf") || name.equals("opaldesk_app_bounds.conf"))
                && Files.size(source) == 0) {
            try {
                Files.deleteIfExists(source);
            } catch (IOException e) {
                System.err.println("OPALDESK_STORAGE_LEGACY_RETAINED " + name);
            }
            return;
        }
        try {
            Files.move(source, target);
        } catch (IOException moveFailure) {
            // Old root-owned files may be readable but not removable in the sticky legacy directory.
            // Copy through a private temporary file, without overwriting a newer destination.
            Path tmp = Files.createTempFile(target.getParent(), ".migrate-", ".tmp");
            try {
                Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);
                if (!Files.isRegularFile(tmp, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Unsafe migration source: " + source);
                }
                Files.move(tmp, target);
            } finally {
                Files.deleteIfExists(tmp);
            }
            System.err.println("OPALDESK_STORAGE_LEGACY_RETAINED " + name);
        }
    }

}
