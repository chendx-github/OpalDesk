package io.github.lengsukq.opaldesk.daemon.compositor;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.UserProfileAppPolicy;
import io.github.lengsukq.opaldesk.daemon.stream.SimpleJson;

/**
 * State container for a single desktop window in the Universal Per-Window Compositor.
 * Pure Java 11 so all compositor state transitions and JSON snapshots are 100% unit-testable.
 */
public final class WindowSession {
    public final int windowId;
    public final String pkg;
    public final int userId;
    public final String profileType;
    public String activityClass;
    public boolean pendingActivitySwitch = false;
    /** Pending widget click supplies its own Activity, rather than the launcher intent. */
    public long widgetActionUntilMs = 0L;
    public boolean widgetActionOnly = false;
    public boolean independentTask = false;

    public String title;
    public String state;          // LIVE | HIBERNATED | MINIMIZED
    public String presentation;   // FLOATING | MAXIMIZED | SNAP_*
    public IntRect frame;         // Outer window frame on compositor canvas (includes header chrome)
    public IntRect restoreFrame;  // Saved floating frame prior to maximize/snap
    /**
     * Exact frame / presentation captured when the window entered fullscreen. They only describe a
     * window that is <em>currently</em> fullscreen: {@link #setPresentation(String)} drops them on every
     * other presentation, so "exit fullscreen" can never resurrect a bookmark that belongs to a state
     * the window no longer has.
     */
    public IntRect preFullscreenFrame; // Exact frame immediately before entering fullscreen
    public String preFullscreenPresentation; // Exact presentation immediately before entering fullscreen
    public IntRect preStageFrame;
    public IntRect preStageRestoreFrame;
    public String preStagePresentation;
    /** Transient app-requested orientation never replaces the user's saved geometry. */
    public IntRect preAutoOrientationFrame;
    public boolean manualOrientationOverride;
    public String orientationActivityKey = "";
    public int orientationRequest = Integer.MIN_VALUE;

    public int contentWidth;      // VirtualDisplay internal pixel width
    public int contentHeight;     // VirtualDisplay internal pixel height
    public int contentDpi;        // VirtualDisplay internal densityDpi
    /** VirtualDisplay pixels are pinned to the profile preset (dragging only scales the client view). */
    public boolean resolutionLocked = false;
    /** {@code BridgeProtocol.ORIENTATION_*}: who decides this window's direction. */
    public int orientationMode = BridgeProtocol.ORIENTATION_IGNORE;
    /** Live {@code Display.getRotation()} of this window's VirtualDisplay (0..3). */
    public int displayRotation = 0;
    /**
     * The upright (unrotated) box this window had before an app-driven quarter turn swapped it into
     * its landscape shape. Only meaningful while {@link #rotationLandscape} is set.
     */
    public IntRect preRotationFrame;
    /**
     * {@code true} while {@link #frame} is the landscape shape <em>derived</em> from a rotated
     * "follow the app" display: the user's box is {@link #preRotationFrame}, and every persistence
     * path records that one so a window closed while its app is landscape reopens at the size the
     * user chose instead of one rotation away from it.
     */
    public boolean rotationLandscape = false;

    public int displayId = -1;
    public String vdUniqueId = "";
    public int taskId = -1;
    public int taskConfirmedDisplayId = -1;
    public int zOrder = 0;
    public boolean focused = false;
    /** Wall-clock time this window last took focus; serialized as the helper's read-only MRU key. */
    public long lastActiveAtMs = 0L;
    public long lastLaunchAtMs = 0L;
    public long lastResizeAtMs = 0L;
    public long minimizedAtMs = 0L;
    public int emptyDisplayTicks = 0;
    public long emptySinceMs = 0L;
    public long snapshotVersion = 0L;
    public byte[] hibernatedSnapshotBytes;

    /**
     * The window's client {@code Surface} was released because the UI process went away, not because the
     * user minimized or closed the window. While set, reconciliation must not minimize, close or idle-release
     * the window and its {@code VirtualDisplay} stays leased, so the returning client re-attaches to the
     * same display and task instead of rebuilding the window (which would reload the App).
     */
    public boolean awaitingHelperReattach = false;

    public WindowSession(
            int windowId,
            String pkg,
            String activityClass,
            String title,
            IntRect initialFrame,
            int contentWidth,
            int contentHeight,
            int contentDpi,
            long nowMs) {
        this(windowId, pkg, UserProfileAppPolicy.PRIMARY_USER_ID, UserProfileAppPolicy.PROFILE_PRIMARY,
                activityClass, title, initialFrame, contentWidth, contentHeight, contentDpi, nowMs);
    }

    public WindowSession(
            int windowId,
            String pkg,
            int userId,
            String profileType,
            String activityClass,
            String title,
            IntRect initialFrame,
            int contentWidth,
            int contentHeight,
            int contentDpi,
            long nowMs) {
        this.windowId = windowId;
        this.pkg = pkg != null ? pkg : "";
        this.userId = Math.max(0, userId);
        this.profileType = UserProfileAppPolicy.normalizeProfileType(profileType, this.userId);
        this.activityClass = activityClass != null ? activityClass : "";
        this.title = (title != null && !title.isEmpty()) ? title : this.pkg;
        // Start in LIVE so client mounts TextureView and calls attachWindowSurface() immediately;
        // isLive() remains false until displayId > 0 is assigned.
        this.state = BridgeProtocol.STATE_LIVE;
        this.presentation = BridgeProtocol.PRES_FLOATING;
        this.frame = initialFrame;
        this.restoreFrame = initialFrame;
        this.contentWidth = contentWidth;
        this.contentHeight = contentHeight;
        this.contentDpi = contentDpi;
        this.lastActiveAtMs = nowMs;
        this.lastLaunchAtMs = nowMs;
    }

    /**
     * Records a live VirtualDisplay resize transition and clears any transient
     * empty-display ticks accumulated while the display momentarily transitioned through STATE_OFF.
     */
    public void markResized(long nowMs) {
        this.lastResizeAtMs = nowMs;
        this.emptyDisplayTicks = 0;
        this.emptySinceMs = 0L;
    }

    /**
     * Sets the presentation and keeps the fullscreen restore bookmark in step: the bookmark is only
     * meaningful while the window is fullscreen, so any other presentation drops it. Fullscreen is a
     * render-layer state, so this is the single place that decides whether it exists.
     */
    public void setPresentation(String next) {
        this.presentation = next;
        if (!BridgeProtocol.PRES_FULLSCREEN.equals(next)) clearPreFullscreenBookmark();
    }

    /** Drops the frame / presentation remembered when the window entered fullscreen. */
    public void clearPreFullscreenBookmark() {
        this.preFullscreenFrame = null;
        this.preFullscreenPresentation = null;
    }

    public boolean matchesApp(String targetPkg, int targetUserId) {
        return targetPkg != null && targetPkg.equals(this.pkg) && this.userId == Math.max(0, targetUserId);
    }

    public String appKey() {
        return UserProfileAppPolicy.formatAppKey(pkg, userId);
    }

    public boolean isLive() {
        return BridgeProtocol.STATE_LIVE.equals(state) && displayId > 0;
    }

    public boolean isMinimized() {
        return BridgeProtocol.STATE_MINIMIZED.equals(state);
    }

    public boolean isHibernated() {
        return BridgeProtocol.STATE_HIBERNATED.equals(state);
    }

    /**
     * The rect a live "exit fullscreen" would restore, for consumers that persist a layout themselves
     * (the helper's saved slots). A fullscreen window must never hand out its fullscreen box: that would
     * make the restored window immersive. Fullscreen is a render-layer state, not a parameter.
     */
    public IntRect restoreFrameForScene() {
        if (rotationLandscape && preRotationFrame != null && !preRotationFrame.isEmpty()) {
            return preRotationFrame;
        }
        IntRect f = BridgeProtocol.PRES_FULLSCREEN.equals(presentation)
                ? firstNonEmpty(preFullscreenFrame, restoreFrame, frame)
                : firstNonEmpty(restoreFrame, frame);
        return f != null ? f : frame;
    }

    /**
     * The upright box: {@link #frame} itself, unless an app-driven rotation currently derives the
     * landscape shape from it. Persistence uses this so the stored rect never carries a derived shape.
     */
    public IntRect uprightFrame() {
        return (rotationLandscape && preRotationFrame != null && !preRotationFrame.isEmpty())
                ? preRotationFrame : frame;
    }

    /** Forgets the derived landscape shape (the window is back on its upright box, or it went away). */
    public void clearRotationShape() {
        rotationLandscape = false;
        preRotationFrame = null;
    }

    /** The presentation a live "exit fullscreen" would restore; the live one otherwise. */
    public String restorePresentationForScene() {
        if (!BridgeProtocol.PRES_FULLSCREEN.equals(presentation)) return presentation;
        String prev = preFullscreenPresentation;
        return (prev != null && !prev.isEmpty() && !BridgeProtocol.PRES_FULLSCREEN.equals(prev))
                ? prev : BridgeProtocol.PRES_FLOATING;
    }

    private static IntRect firstNonEmpty(IntRect... candidates) {
        if (candidates == null) return null;
        for (IntRect c : candidates) {
            if (c != null && !c.isEmpty()) return c;
        }
        return null;
    }

    /**
     * Window JSON plus the provenance of the applied VirtualDisplay spec: {@code contentW/contentH/
     * contentDpi} are the applied (post-clamp) values, {@code vdSrc} names the input that produced the
     * pixels ({@code custom|lock|profile}) and {@code vdReqW}/{@code vdReqH} echo the raw pixels the
     * user typed, so a clamped pin is explainable from the scene dump alone.
     */
    public String toJson(String vdSpecSource, io.github.lengsukq.opaldesk.daemon.DaemonConfig.DisplayOverride requestedOverride) {
        int requestedWidth = (requestedOverride != null && requestedOverride.hasPixels()) ? requestedOverride.width : 0;
        int requestedHeight = (requestedOverride != null && requestedOverride.hasPixels()) ? requestedOverride.height : 0;
        SimpleJson.ObjectBuilder b = new SimpleJson.ObjectBuilder()
                .put("windowId", windowId)
                .put("pkg", pkg)
                .put("userId", userId)
                .put("cls", activityClass)
                .put("title", title)
                .put("state", state)
                .put("presentation", presentation)
                .put("left", frame.left)
                .put("top", frame.top)
                .put("right", frame.right)
                .put("bottom", frame.bottom)
                .put("contentW", contentWidth)
                .put("contentH", contentHeight)
                .put("contentDpi", contentDpi)
                .put("vdSrc", vdSpecSource != null ? vdSpecSource : "")
                .put("vdReqW", requestedWidth)
                .put("vdReqH", requestedHeight)
                .put("resolutionLocked", resolutionLocked)
                .put("orientationMode", orientationMode)
                .put("restoreL", restoreFrameForScene().left)
                .put("restoreT", restoreFrameForScene().top)
                .put("restoreR", restoreFrameForScene().right)
                .put("restoreB", restoreFrameForScene().bottom)
                .put("restoreP", restorePresentationForScene())

                .put("displayRotation", displayRotation)
                .put("displayId", displayId)
                .put("displayUniqueId", vdUniqueId)
                .put("taskId", taskId)
                .put("taskVerified", displayId > 0 && taskId > 0 && taskConfirmedDisplayId == displayId)
                .put("widgetActionPending", widgetActionUntilMs > System.currentTimeMillis())
                .put("zOrder", zOrder)
                .put("focused", focused)
                // Read-only MRU stamp: the helper's Alt+Tab row orders by real usage, never z-order.
                .put("lastActiveAt", lastActiveAtMs)
                .put("snapshotVer", snapshotVersion)
                .put("hasSnapshot", hibernatedSnapshotBytes != null && hibernatedSnapshotBytes.length > 0);
        if (!profileType.isEmpty()) {
            b.put("profileType", profileType);
        }
        if (!manualOrientationOverride && orientationRequest != Integer.MIN_VALUE && preStageFrame == null) {
            b.put("appOrientationDirection", AppOrientationPolicy.direction(orientationRequest));
        }
        if (preAutoOrientationFrame != null) {
            b.put("orientationBaseLeft", preAutoOrientationFrame.left)
                .put("orientationBaseTop", preAutoOrientationFrame.top)
                .put("orientationBaseRight", preAutoOrientationFrame.right)
                .put("orientationBaseBottom", preAutoOrientationFrame.bottom);
        }
        return b.build();
    }
}
