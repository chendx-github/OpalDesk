package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * One durable per-App window record: every parameter the compositor needs to reopen a window exactly
 * the way the user left it, keyed by {@code pkg} + {@code userId} so an app clone keeps its own copy.
 *
 * <p>The record is written automatically - a baseline the first time a window appears and an update
 * on every settled change - so an App that was opened once and never manually saved still reopens
 * with its last parameters.
 *
 * <p>{@link #FIELDS} is the single field registry: {@link #encodeLine(WindowSnapshot)} and
 * {@link #decodeLine(String)} both walk it, so a new parameter cannot be serialized on one side and
 * forgotten on the other. {@code WindowSnapshotRegistryTest} asserts by reflection that the registry
 * covers every field of this class, which is what stops a future window parameter from being
 * silently dropped from the file.
 */
public final class WindowSnapshot {

    /** Version header of {@code opaldesk_window_snapshots.conf}. */
    public static final String HEADER = "# opaldesk window snapshot v1: one line per App instance, k=v pairs\n";

    /**
     * Default of {@link #profileTier}. The tier's only remaining meaning is the persisted historical
     * value: the profile enum upstream dropped is gone, but the column stays so a snapshot written by an
     * older build keeps (and re-writes) the tier string it had instead of being skipped or losing data.
     */
    public static final String PROFILE_TIER_DEFAULT = "RESPONSIVE";

    /** {@link #mouseScheme} / {@link #scalePct} value meaning "follow the global default". */
    public static final int FOLLOW_GLOBAL = -1;
    /** {@link #scalePct} value meaning "follow the global window DPI scale". */
    public static final int SCALE_FOLLOW_GLOBAL = 0;

    /**
     * One registered field: its conf key plus the codec half of the pair. A field that is added to
     * this class must get a registry entry, otherwise the registry test fails and the value would
     * never reach the file.
     */
    public static final class Field {
        public final String key;
        private final Function<WindowSnapshot, String> encode;
        private final BiConsumer<Builder, String> decode;

        private Field(String key, Function<WindowSnapshot, String> encode, BiConsumer<Builder, String> decode) {
            this.key = key;
            this.encode = encode;
            this.decode = decode;
        }

        String encode(WindowSnapshot snapshot) {
            return encode.apply(snapshot);
        }

        void decode(Builder builder, String raw) {
            decode.accept(builder, raw);
        }
    }

    /** The wire order of the file; {@code pkg}/{@code userId} first so a line always names its owner. */
    public static final List<Field> FIELDS = Collections.unmodifiableList(Arrays.asList(
            text("pkg", s -> s.pkg, (b, v) -> b.pkg = v),
            integer("userId", s -> s.userId, (b, v) -> b.userId = v),
            decimal("leftRatio", s -> s.leftRatio, (b, v) -> b.leftRatio = v),
            decimal("topRatio", s -> s.topRatio, (b, v) -> b.topRatio = v),
            decimal("rightRatio", s -> s.rightRatio, (b, v) -> b.rightRatio = v),
            decimal("bottomRatio", s -> s.bottomRatio, (b, v) -> b.bottomRatio = v),
            text("presentation", s -> s.presentation, (b, v) -> b.presentation = v),
            integer("scalePct", s -> s.scalePct, (b, v) -> b.scalePct = v),
            text("profileTier", s -> s.profileTier, (b, v) -> b.profileTier = v),
            integer("orientationMode", s -> s.orientationMode, (b, v) -> b.orientationMode = v),
            integer("mouseScheme", s -> s.mouseScheme, (b, v) -> b.mouseScheme = v),
            integer("displayWidth", s -> s.displayWidth, (b, v) -> b.displayWidth = v),
            integer("displayHeight", s -> s.displayHeight, (b, v) -> b.displayHeight = v),
            integer("displayDpi", s -> s.displayDpi, (b, v) -> b.displayDpi = v),
            flag("resolutionLocked", s -> s.resolutionLocked, (b, v) -> b.resolutionLocked = v),
            stamp("updatedAtMs", s -> s.updatedAtMs, (b, v) -> b.updatedAtMs = v)));

    public final String pkg;
    public final int userId;
    /** Normalized window frame (canvas ratios), so the record survives a workspace size change. */
    public final float leftRatio;
    public final float topRatio;
    public final float rightRatio;
    public final float bottomRatio;
    /** {@code FLOATING | MAXIMIZED | FULLSCREEN | SNAP_*} - maximize/fullscreen are covered here. */
    public final String presentation;
    /** Per-App render scale percent; {@link #SCALE_FOLLOW_GLOBAL} follows the global window scale. */
    public final int scalePct;
    /**
     * The window's historical direction tier, persisted verbatim ({@link #PROFILE_TIER_DEFAULT} for a
     * record that never had one). Read and written as an opaque string: no build validates or interprets
     * it any more, so upgrading can never drop a record or rewrite the user's stored value.
     */
    public final String profileTier;
    /** {@code BridgeProtocol.ORIENTATION_*}: who decides the window's direction. */
    public final int orientationMode;
    /** Per-App mouse grade wire code; {@link #FOLLOW_GLOBAL} follows the global default. */
    public final int mouseScheme;
    /** Pinned VirtualDisplay pixels and/or density; {@code 0} means "follow the window/profile". */
    public final int displayWidth;
    public final int displayHeight;
    public final int displayDpi;
    public final boolean resolutionLocked;
    /** When this record was last captured; the dump uses it to prove the values are live. */
    public final long updatedAtMs;

    private WindowSnapshot(Builder b) {
        this.pkg = b.pkg != null ? b.pkg : "";
        this.userId = Math.max(0, b.userId);
        // Reuse the geometry value object so the ratios are clamped exactly like the bounds file.
        DaemonConfig.SavedWindowBounds normalized = new DaemonConfig.SavedWindowBounds(
                b.leftRatio, b.topRatio, b.rightRatio, b.bottomRatio, b.presentation);
        this.leftRatio = normalized.leftRatio;
        this.topRatio = normalized.topRatio;
        this.rightRatio = normalized.rightRatio;
        this.bottomRatio = normalized.bottomRatio;
        this.presentation = normalized.presentation;
        this.scalePct = (b.scalePct > 0) ? b.scalePct : SCALE_FOLLOW_GLOBAL;
        this.profileTier = normalizeTier(b.profileTier);
        this.orientationMode = BridgeProtocol.normalizeOrientationMode(b.orientationMode);
        this.mouseScheme = (b.mouseScheme >= 0) ? b.mouseScheme : FOLLOW_GLOBAL;
        this.displayWidth = Math.max(0, b.displayWidth);
        this.displayHeight = Math.max(0, b.displayHeight);
        this.displayDpi = Math.max(0, b.displayDpi);
        this.resolutionLocked = b.resolutionLocked;
        this.updatedAtMs = Math.max(0L, b.updatedAtMs);
    }

    /** Mutable staging object for parsing; {@link #build()} applies the same clamps as capture. */
    public static final class Builder {
        public String pkg;
        public int userId;
        public float leftRatio;
        public float topRatio;
        public float rightRatio;
        public float bottomRatio;
        public String presentation = BridgeProtocol.PRES_FLOATING;
        public int scalePct;
        public String profileTier = PROFILE_TIER_DEFAULT;
        public int orientationMode = BridgeProtocol.ORIENTATION_IGNORE;
        public int mouseScheme = FOLLOW_GLOBAL;
        public int displayWidth;
        public int displayHeight;
        public int displayDpi;
        public boolean resolutionLocked;
        public long updatedAtMs;

        public WindowSnapshot build() {
            return new WindowSnapshot(this);
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The saved geometry in the same value object the bounds file uses. */
    public DaemonConfig.SavedWindowBounds toBounds() {
        return new DaemonConfig.SavedWindowBounds(leftRatio, topRatio, rightRatio, bottomRatio, presentation);
    }

    /** Conf key of this record: the user profile is part of the identity (app clones stay separate). */
    public String key() {
        return key(pkg, userId);
    }

    public static String key(String pkg, int userId) {
        return (userId > 0) ? pkg + "@" + userId : pkg;
    }

    /** The single serialize entry: registry order, {@code k=v} pairs, one line per App instance. */
    public static String encodeLine(WindowSnapshot snapshot) {
        StringBuilder sb = new StringBuilder(160);
        for (int i = 0; i < FIELDS.size(); i++) {
            Field field = FIELDS.get(i);
            if (i > 0) sb.append(',');
            sb.append(field.key).append('=').append(field.encode(snapshot));
        }
        return sb.toString();
    }

    /**
     * The single parse entry: unknown keys are ignored and a missing key keeps its default, so a file
     * written by an older or a newer build always loads. Returns {@code null} for a line without a
     * usable package name.
     */
    public static WindowSnapshot decodeLine(String line) {
        if (line == null) return null;
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return null;
        Builder builder = new Builder();
        for (String pair : trimmed.split(",")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String rawKey = pair.substring(0, eq).trim();
            String value = pair.substring(eq + 1).trim();
            Field field = fieldByKey(rawKey);
            if (field == null) continue;
            field.decode(builder, value);
        }
        if (!DaemonConfig.PackagePolicy.isValidPackageName(builder.pkg)) return null;
        return builder.build();
    }

    public static Field fieldByKey(String key) {
        for (Field field : FIELDS) {
            if (field.key.equals(key)) return field;
        }
        return null;
    }

    /** One-line human dump: what the record holds and how old it is. */
    public String describe() {
        return "pkg=" + pkg + " uid=" + userId
                + " pres=" + presentation
                + " rect=" + round(leftRatio) + "," + round(topRatio) + "-" + round(rightRatio) + "," + round(bottomRatio)
                + " scale=" + (scalePct == SCALE_FOLLOW_GLOBAL ? "global" : scalePct + "%")
                + " tier=" + profileTier
                + " ori=" + orientationMode
                + " mouse=" + (mouseScheme == FOLLOW_GLOBAL ? "global" : String.valueOf(mouseScheme))
                + " disp=" + displayWidth + "x" + displayHeight + "@" + displayDpi
                + " lock=" + (resolutionLocked ? 1 : 0)
                + " at=" + updatedAtMs;
    }

    private static String round(float ratio) {
        return String.format(java.util.Locale.ROOT, "%.4f", ratio);
    }

    private static String normalizeTier(String raw) {
        if (raw == null) return PROFILE_TIER_DEFAULT;
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? PROFILE_TIER_DEFAULT : trimmed;
    }

    private static Field text(String key, Function<WindowSnapshot, String> get, BiConsumer<Builder, String> set) {
        return new Field(key,
                s -> {
                    String value = get.apply(s);
                    return (value == null) ? "" : value;
                },
                set);
    }

    private static Field integer(String key, Function<WindowSnapshot, Integer> get, BiConsumer<Builder, Integer> set) {
        return new Field(key, s -> String.valueOf(get.apply(s)), (b, raw) -> {
            try {
                set.accept(b, Integer.parseInt(raw));
            } catch (NumberFormatException ignored) {
            }
        });
    }

    private static Field decimal(String key, Function<WindowSnapshot, Float> get, BiConsumer<Builder, Float> set) {
        return new Field(key, s -> String.valueOf(get.apply(s)), (b, raw) -> {
            try {
                set.accept(b, Float.parseFloat(raw));
            } catch (NumberFormatException ignored) {
            }
        });
    }

    private static Field flag(String key, Function<WindowSnapshot, Boolean> get, BiConsumer<Builder, Boolean> set) {
        return new Field(key, s -> get.apply(s) ? "1" : "0",
                (b, raw) -> set.accept(b, "1".equals(raw) || "true".equalsIgnoreCase(raw)));
    }

    private static Field stamp(String key, Function<WindowSnapshot, Long> get, BiConsumer<Builder, Long> set) {
        return new Field(key, s -> String.valueOf(get.apply(s)), (b, raw) -> {
            try {
                set.accept(b, Long.parseLong(raw));
            } catch (NumberFormatException ignored) {
            }
        });
    }

    /** Registry keys, in wire order - the completeness check compares this with the class fields. */
    public static List<String> registryKeys() {
        List<String> keys = new ArrayList<>(FIELDS.size());
        for (Field field : FIELDS) keys.add(field.key);
        return keys;
    }
}
