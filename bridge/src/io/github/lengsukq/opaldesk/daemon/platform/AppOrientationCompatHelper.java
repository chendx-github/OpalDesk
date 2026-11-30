package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig.PackagePolicy;
import io.github.lengsukq.opaldesk.daemon.util.ShellCommand;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure JVM-testable, 100% AOSP-standard {@code platform_compat} orientation helper for apps
 * running inside OpalDesk's landscape/resizable VirtualDisplays.
 *
 * <p>Why: VirtualDisplays set {@code ignoreOrientationRequest=true} so portrait-locked apps cannot
 * twist the desktop sideways. On Android 14–17, however, when an app (or its 2nd-level Activity,
 * e.g. a Flutter video detail page calling {@code setRequestedOrientation(PORTRAIT)}) requests
 * portrait on a landscape VirtualDisplay, Android's AppCompat letterbox engine crops it into a
 * centered vertical pillarbox with black bars on both sides ({@code letterBoxed=true}), even when
 * the window is fullscreen and {@code RESIZE_MODE_RESIZEABLE}.
 *
 * <p>Enabling standard overridable AOSP {@code platform_compat} change IDs via
 * {@code am compat ... --no-kill} (zero root, zero OEM reflection) lets portrait-locked 2nd-level
 * pages expand cleanly to fill the full VirtualDisplay without restarting the app, and resets them
 * cleanly on daemon shutdown.
 */
public final class AppOrientationCompatHelper {
    /** Android 14 (API 34) introduced overridable {@code OVERRIDE_ANY_ORIENTATION_TO_USER}. */
    public static final int MIN_COMPAT_SDK = 34;
    /** Android 16 (API 36) introduced {@code UNIVERSAL_RESIZABLE_BY_DEFAULT}. */
    public static final int MIN_UNIVERSAL_RESIZABLE_SDK = 36;

    public static final long CHANGE_OVERRIDE_ANY_ORIENTATION_TO_USER = 310816437L;
    public static final long CHANGE_IGNORE_REQUESTED_ORIENTATION = 254631730L;
    public static final long CHANGE_OVERRIDE_UNDEFINED_ORIENTATION_TO_PORTRAIT = 265452344L;
    public static final long CHANGE_UNIVERSAL_RESIZABLE_BY_DEFAULT = 357141415L;

    private static final long COMPAT_CMD_TIMEOUT_MS = 1200L;

    /** Command runner abstraction for deterministic JVM unit testing. */
    public interface CommandExecutor {
        boolean run(String[] argv);
    }

    private final CommandExecutor executor;
    private final Set<String> appliedPackages = ConcurrentHashMap.newKeySet();

    public AppOrientationCompatHelper() {
        this(argv -> {
            ShellCommand.Result res = ShellCommand.runWithTimeout(argv, COMPAT_CMD_TIMEOUT_MS);
            return res != null && !res.timedOut && res.exitCode == 0;
        });
    }

    AppOrientationCompatHelper(CommandExecutor executor) {
        this.executor = executor;
    }

    public static boolean shouldApplyForPackage(int sdkInt, String pkg) {
        if (sdkInt < MIN_COMPAT_SDK || pkg == null || pkg.isEmpty()) return false;
        if (!PackagePolicy.isValidPackageName(pkg) || PackagePolicy.isBlockedWindowPkg(pkg)) return false;
        if ("android".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || "com.android.settings".equals(pkg)) {
            return false;
        }
        return true;
    }

    public static String[] buildApplyCommand(int sdkInt, String pkg) {
        StringBuilder script = new StringBuilder();
        script.append("am compat enable --no-kill ")
                .append(CHANGE_OVERRIDE_ANY_ORIENTATION_TO_USER).append(" \"$1\"; ");
        script.append("am compat enable --no-kill ")
                .append(CHANGE_IGNORE_REQUESTED_ORIENTATION).append(" \"$1\"; ");
        script.append("am compat disable --no-kill ")
                .append(CHANGE_OVERRIDE_UNDEFINED_ORIENTATION_TO_PORTRAIT).append(" \"$1\"");
        if (sdkInt >= MIN_UNIVERSAL_RESIZABLE_SDK) {
            script.append("; am compat enable --no-kill ")
                    .append(CHANGE_UNIVERSAL_RESIZABLE_BY_DEFAULT).append(" \"$1\"");
        }
        return new String[]{"sh", "-c", script.toString(), "_", pkg};
    }

    public static String[] buildResetCommand(int sdkInt, String pkg) {
        StringBuilder script = new StringBuilder();
        script.append("am compat reset --no-kill ")
                .append(CHANGE_OVERRIDE_ANY_ORIENTATION_TO_USER).append(" \"$1\"; ");
        script.append("am compat reset --no-kill ")
                .append(CHANGE_IGNORE_REQUESTED_ORIENTATION).append(" \"$1\"; ");
        script.append("am compat reset --no-kill ")
                .append(CHANGE_OVERRIDE_UNDEFINED_ORIENTATION_TO_PORTRAIT).append(" \"$1\"");
        if (sdkInt >= MIN_UNIVERSAL_RESIZABLE_SDK) {
            script.append("; am compat reset --no-kill ")
                    .append(CHANGE_UNIVERSAL_RESIZABLE_BY_DEFAULT).append(" \"$1\"");
        }
        return new String[]{"sh", "-c", script.toString(), "_", pkg};
    }

    /**
     * Applies AOSP orientation compat overrides once per package per daemon session so portrait-
     * locked 1st/2nd-level pages fill fullscreen and landscape VirtualDisplays without pillarbox bars.
     */
    public boolean ensureApplied(int sdkInt, String pkg) {
        if (!shouldApplyForPackage(sdkInt, pkg)) return false;
        if (!appliedPackages.add(pkg)) return true;
        boolean ok = executor.run(buildApplyCommand(sdkInt, pkg));
        System.out.println("OPALDESK_APP_ORIENTATION_COMPAT pkg=" + pkg
                + " sdk=" + sdkInt + " ok=" + ok);
        return ok;
    }

    /** Resets all compat overrides applied during this daemon session on clean shutdown. */
    public void resetAllApplied(int sdkInt) {
        if (sdkInt < MIN_COMPAT_SDK || appliedPackages.isEmpty()) {
            appliedPackages.clear();
            return;
        }
        List<String> snapshot = new ArrayList<>(appliedPackages);
        appliedPackages.clear();
        for (String pkg : snapshot) {
            try {
                executor.run(buildResetCommand(sdkInt, pkg));
            } catch (RuntimeException ignored) {
            }
        }
    }
}
