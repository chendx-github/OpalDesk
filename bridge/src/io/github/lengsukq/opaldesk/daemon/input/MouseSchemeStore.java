package io.github.lengsukq.opaldesk.daemon.input;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Daemon-side source of truth for the per-app mouse semantics grade plus the global default.
 *
 * <p>The helper owns the durable copy (it is the only side with {@code SharedPreferences}) and
 * pushes the whole map on every binder connect and on every change ({@code TX_SET_MOUSE_SCHEME}),
 * exactly like the other per-app override channels. Keeping the runtime copy here — instead of
 * re-reading a pref per injected event — is what makes the injection hot path one map lookup.
 */
public final class MouseSchemeStore {
    private static final Map<String, MouseScheme> BY_PACKAGE = new ConcurrentHashMap<>();
    private static volatile MouseScheme globalDefault = MouseScheme.REAL_MOUSE;

    private MouseSchemeStore() {}

    public static MouseScheme getGlobalDefault() {
        return globalDefault;
    }

    public static void setGlobalDefault(MouseScheme scheme) {
        globalDefault = (scheme != null) ? scheme : MouseScheme.REAL_MOUSE;
    }

    /** Effective grade for one window: the per-app override wins over the global default. */
    public static MouseScheme resolve(String pkg) {
        if (pkg == null || pkg.isEmpty()) return globalDefault;
        MouseScheme per = BY_PACKAGE.get(pkg);
        return (per != null) ? per : globalDefault;
    }

    /** Clears one app's override so it follows the global default again. */
    public static void clear(String pkg) {
        if (pkg != null && !pkg.isEmpty()) BY_PACKAGE.remove(pkg);
    }

    public static void put(String pkg, MouseScheme scheme) {
        if (pkg == null || pkg.isEmpty()) return;
        BY_PACKAGE.put(pkg, (scheme != null) ? scheme : MouseScheme.REAL_MOUSE);
    }

    public static void replaceAll(Map<String, MouseScheme> schemes) {
        BY_PACKAGE.clear();
        if (schemes != null) {
            for (Map.Entry<String, MouseScheme> entry : schemes.entrySet()) {
                put(entry.getKey(), entry.getValue());
            }
        }
    }

    public static Map<String, MouseScheme> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(BY_PACKAGE));
    }

    /** Serializes the overrides as sorted {@code pkg=wire} lines (the daemon-log/dump shape). */
    public static String formatPayload() {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, MouseScheme> entry : new java.util.TreeMap<>(BY_PACKAGE).entrySet()) {
            if (out.length() > 0) out.append('\n');
            out.append(entry.getKey()).append('=').append(entry.getValue().wire());
        }
        return out.toString();
    }

    /**
     * Parses {@code pkg=scheme} lines from a {@code TX_SET_MOUSE_SCHEME} replace-all payload.
     * {@code scheme} is either the wire code or {@code real_mouse}/{@code scrcpy}/{@code touch}.
     * Malformed lines are skipped (a half-written pref must never clear every override).
     */
    public static Map<String, MouseScheme> parsePayload(String raw) {
        Map<String, MouseScheme> parsed = new LinkedHashMap<>();
        if (raw == null) return parsed;
        for (String line : raw.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            int sep = trimmed.indexOf('=');
            if (sep <= 0 || sep == trimmed.length() - 1) continue;
            String pkg = trimmed.substring(0, sep).trim();
            String value = trimmed.substring(sep + 1).trim();
            if (pkg.isEmpty()) continue;
            MouseScheme scheme;
            try {
                scheme = MouseScheme.fromWire(Integer.parseInt(value));
            } catch (NumberFormatException ignored) {
                scheme = MouseScheme.parseName(value);
            }
            parsed.put(pkg, scheme);
        }
        return parsed;
    }

    /** Test hook: restores the shipping default so JVM tests never leak state into each other. */
    public static void resetForTest() {
        BY_PACKAGE.clear();
        globalDefault = MouseScheme.REAL_MOUSE;
    }
}
