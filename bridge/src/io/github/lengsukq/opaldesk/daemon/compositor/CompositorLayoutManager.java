package io.github.lengsukq.opaldesk.daemon.compositor;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.WindowSnapGeometry;
import io.github.lengsukq.opaldesk.daemon.platform.DisplayOrientationPolicy;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * Pure JVM window frame, snap/maximize/fullscreen/orientation layout, DPI spec, and Z-order
 * focus manager for {@link CompositorEngine}. All methods assume the caller holds the engine lock.
 */
final class CompositorLayoutManager {
    /** Deferred VirtualDisplay resize executed outside {@link CompositorEngine}'s state lock. */
    static final class PendingDisplayResize {
        final int windowId;
        final int width;
        final int height;
        final int dpi;
        /**
         * {@code false} when the resolved spec is byte-identical to what the session already carries,
         * which is the case for a resolution-locked (or pixel-pinned) window whose frame just changed
         * presentation. {@code CompositorEngine} uses it to drop the platform {@code resize()} entirely
         * instead of making the app re-layout for a size it already has.
         */
        final boolean specChanged;

        PendingDisplayResize(int windowId, int width, int height, int dpi, boolean specChanged) {
            this.windowId = windowId;
            this.width = width;
            this.height = height;
            this.dpi = dpi;
            this.specChanged = specChanged;
        }
    }

    boolean canFollowOrientationLocked(WindowSession ws) {
        return ws.preStageFrame == null && (BridgeProtocol.PRES_FLOATING.equals(ws.presentation)
                || BridgeProtocol.PRES_MAXIMIZED.equals(ws.presentation)
                || BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation));
    }

    private final DaemonConfig config;
    private final CompositorEngine.AppRuntimeBridge runtimeBridge;
    private int nextZOrder = 1;
    /** Last (source, budget, applied spec) triple logged by {@link #notePixelBudgetLocked}. */
    private String lastPixelBudgetSignature = "";
    /** Last applied pinned-spec signature logged per package by {@link #noteAppOverrideClampLocked}. */
    private final java.util.Map<String, String> lastAppOverrideClampSignature = new java.util.HashMap<>();
    /** Window ids whose baseline window snapshot has already been written by this desktop session. */
    private final java.util.Set<Integer> baselineSnapshottedWindowIds = new java.util.HashSet<>();
    /** Logical short edge the responsive tier targets for the workspace, in dp (see the geometry class). */
    private static final int RESPONSIVE_TARGET_SHORT_DP = 800;

    CompositorLayoutManager(
            DaemonConfig config,
            CompositorEngine.AppRuntimeBridge runtimeBridge) {
        this.config = config;
        this.runtimeBridge = runtimeBridge;
    }

    /**
     * The single resolver of a window's VirtualDisplay spec, i.e. the only implementation of
     * {@code per-App 覆盖 > 全局默认 > profile 档位推导}:
     *
     * <ol>
     *   <li><b>per-App</b> ({@link DaemonConfig#getAppDisplayOverride} plus the "lock resolution"
     *       flag): the user's own pixels for that package, clamped to the presentation budget.</li>
     *   <li><b>global default</b> ({@link DaemonConfig#hasDefaultWindowPixels}): the default resolution
     *       of new windows. It outranks the profile tier for every app without a per-app pixel override,
     *       so a user who wants every app to open at one logical size does not have to pin each app.</li>
     *   <li><b>profile</b>: the derivation from the live window frame and the profile tier.</li>
     * </ol>
     *
     * Density walks the same chain through {@link DaemonConfig#resolveEffectiveCustomDpi} (per-app dpi
     * then the global default dpi then the derivation), so pixels and density never disagree about the
     * source they came from ({@code vdSrc} reports the pixel half).
     */
    int[] computeWindowSpecLocked(IntRect frame, boolean fullscreen, String pkg) {
        // Per-app display semantics (each row is locked by a unit test in AppDisplayOverrideSemanticsTest):
        //   override pixels | lock | VirtualDisplay pixels        | density
        //   none            | on   | default ?: preset (letterbox)| profile derive
        //   none            | off  | default ?: window            | profile derive
        //   w,h             | on   | clamp(w,h)                    | override.dpi ?: derivation
        //   w,h             | off  | default ?: window            | override.dpi ?: derivation
        //   only dpi        | any  | as the two rows above         | override.dpi (never moves)
        // "Lock resolution" pins pixels only; a custom DPI is an independent dimension, so it applies
        // whether the window is locked or not and is never re-derived from the window geometry.
        DaemonConfig.DisplayOverride override = config.getAppDisplayOverride(pkg);
        boolean locked = config.isAppResolutionLocked(pkg);
        if (locked && override != null && override.hasPixels()) {
            int dpi = override.hasDpi()
                    ? override.dpi
                    : pinnedDensityLocked(pkg, override.width, override.height);
            int[] pinned = DisplayGeometryUtil.clampAppOverrideSpec(
                    override.width, override.height, dpi, presentationPixelBudgetPxLocked());
            noteAppOverrideClampLocked(pkg, override, pinned);
            return pinned;
        }
        if (config.hasDefaultWindowPixels()) {
            // Tier 2 pins the buffer exactly like a per-app pinned spec does, so the app keeps its
            // logical layout while the host window is dragged (it is never re-derived per frame).
            int width = config.getDefaultWindowWidth();
            int height = config.getDefaultWindowHeight();
            int customDpi = config.resolveEffectiveCustomDpi(pkg);
            int dpi = customDpi > 0 ? customDpi : pinnedDensityLocked(pkg, width, height);
            return DisplayGeometryUtil.clampAppOverrideSpec(
                    width, height, dpi, presentationPixelBudgetPxLocked());
        }
        // Locked resolution: the VirtualDisplay is pinned to the window preset, so the live frame and
        // the fullscreen toggle only change host-side render scale (possible letterbox). Without this
        // branch every border drag re-derives pixels *and* density, which makes the app re-flow
        // mid-drag and desyncs the on-screen scale readout from the real buffer size.
        IntRect specFrame = locked ? presetFrameLocked() : frame;
        boolean specFullscreen = !locked && fullscreen;
        int[] spec = DisplayGeometryUtil.resolveWindowBufferSpec(
                specFrame,
                config.getCanvasDpi(),
                specFullscreen,
                config.resolveEffectiveWindowScalePct(pkg),
                runtimeBridge.getHostDisplayDpi(),
                config.resolveEffectiveCustomDpi(pkg),
                config.getWindowSupersampleMode(),
                responsiveWorkspaceDpiLocked());
        // A user-specified density must survive the presentation budget unchanged (issue #7).
        return capToHostPixelBudgetLocked(spec, config.resolveEffectiveCustomDpi(pkg) > 0);
    }

    /**
     * The "preset" size a locked-resolution window keeps while the user drags / re-snaps the host window:
     * the geometry preset the user chose for new windows ({@link DaemonConfig#getDefaultWindowPreset()}).
     * The cascade offset only moves it, never resizes it.
     */
    IntRect presetFrameLocked() {
        return WindowSnapGeometry.computeInitialWindowFrame(
                0, config.getCanvasWidth(), config.getCanvasHeight(), config.getCanvasDpi(),
                config.getDockReservedBottomDp(), config.getTopBarReservedDp(),
                config.getDockReservedLeftDp(), config.getDockReservedRightDp(),
                config.getDefaultWindowPreset());
    }

    /**
     * Caps VirtualDisplay pixels at the pixel count the largest attached presentation surface can show
     * (issue #7): pixels beyond it can never be presented, so they only cost SurfaceFlinger composition
     * and buffer memory. A fullscreen window already equals that surface and therefore stays 1:1.
     *
     * <p>The budget deliberately comes from {@link CompositorEngine.AppRuntimeBridge#getPresentationPixelBudgetPx()}
     * (every attached display) rather than from the primary panel: the same buffer is presented on an
     * HDMI/USB-C host or an OpalCast client too, and capping it at the phone panel silently downgrades a
     * 4K external workstation. Implementations that cannot enumerate displays return {@code 0}, which
     * falls back to the previous primary-panel budget.
     */
    private int[] capToHostPixelBudgetLocked(int[] spec, boolean keepDpi) {
        if (spec == null || spec.length < 3) return spec;
        long budgetPx = presentationPixelBudgetPxLocked();
        if (budgetPx <= 0L) return spec;
        int[] capped = DisplayGeometryUtil.clampToPixelBudget(spec[0], spec[1], spec[2], budgetPx, keepDpi);
        if (capped[0] != spec[0] || capped[1] != spec[1] || capped[2] != spec[2]) {
            notePixelBudgetLocked(keepDpi ? "presentation-max/keepdpi" : "presentation-max", budgetPx, spec, capped);
        }
        return capped;
    }

    /**
     * The pixel count the largest attached presentation surface can show, or {@code 0} when the runtime
     * cannot enumerate displays (callers then skip the cap entirely).
     */
    private long presentationPixelBudgetPxLocked() {
        long budgetPx = runtimeBridge.getPresentationPixelBudgetPx();
        if (budgetPx > 0L) return budgetPx;
        int[] host = runtimeBridge.getHostDisplaySize();
        if (host == null || host.length < 2 || host[0] <= 0 || host[1] <= 0) return 0L;
        return (long) host[0] * (long) host[1];
    }

    /**
     * Density used when the user pinned pixels but no DPI. It must not depend on the live window frame,
     * otherwise a locked window would re-flow on every drag: it is derived from the pinned pixels alone,
     * by mapping their short edge to {@value #RESPONSIVE_TARGET_SHORT_DP}dp - exactly the derivation
     * {@link DisplayGeometryUtil#resolveResponsiveWorkspaceDpi} applies to the workspace, so a pinned
     * window keeps the same logical density the rest of the desktop uses.
     */
    private int pinnedDensityLocked(String pkg, int width, int height) {
        int shortEdge = Math.max(1, Math.min(width, height));
        int baseDpi = Math.round(shortEdge * 160f / RESPONSIVE_TARGET_SHORT_DP);
        return io.github.lengsukq.opaldesk.input.DisplayTuningBounds.resolveResponsiveDpi(
                baseDpi, config.resolveEffectiveWindowScalePct(pkg));
    }

    /**
     * One log anchor per distinct pinned-spec clamp: without it a user-typed 3000x2000 that the pixel
     * budget shrank to something smaller is indistinguishable from a bug.
     */
    private void noteAppOverrideClampLocked(String pkg, DaemonConfig.DisplayOverride override, int[] applied) {
        if (override.width == applied[0] && override.height == applied[1]) return;
        String signature = applied[0] + "x" + applied[1] + "@" + applied[2];
        if (signature.equals(lastAppOverrideClampSignature.get(pkg))) return;
        lastAppOverrideClampSignature.put(pkg, signature);
        System.out.println("OPALDESK_APP_DISPLAY_CLAMP pkg=" + pkg
                + " requested=" + override.width + "x" + override.height
                + " applied=" + applied[0] + "x" + applied[1] + "@" + applied[2] + "dpi");
    }

    /**
     * One log anchor per distinct clamp: the clamp is otherwise silent, which makes "4K host got a
     * phone-sized buffer" reports impossible to attribute. The daemon has no dump command, so this
     * anchor is the only channel that records where the budget came from.
     */
    private void notePixelBudgetLocked(String source, long budgetPx, int[] requested, int[] capped) {
        String signature = source + ':' + budgetPx + ':' + capped[0] + 'x' + capped[1] + '@' + capped[2];
        if (signature.equals(lastPixelBudgetSignature)) return;
        lastPixelBudgetSignature = signature;
        System.out.println("OPALDESK_PIXEL_BUDGET budget=" + budgetPx + "px source=" + source
                + " requested=" + requested[0] + "x" + requested[1] + "@" + requested[2] + "dpi"
                + " applied=" + capped[0] + "x" + capped[1] + "@" + capped[2] + "dpi");
    }

    int responsiveWorkspaceDpiLocked() {
        int w = config.getCanvasWidth();
        int h = config.getCanvasHeight();
        int dpi = config.getCanvasDpi();
        IntRect max = WindowSnapGeometry.computeSnapFrame(
                BridgeProtocol.PRES_MAXIMIZED, w, h, dpi,
                config.getDockReservedBottomDp(), config.getTopBarReservedDp(),
                config.getDockReservedLeftDp(), config.getDockReservedRightDp());
        return DisplayGeometryUtil.resolveResponsiveWorkspaceDpi(w, h, dpi, max);
    }

    private void recordDisplaySpecLocked(
            WindowSession ws, int[] spec, long now, List<PendingDisplayResize> outResizes) {
        ws.resolutionLocked = config.isAppResolutionLocked(ws.pkg);
        if (DisplayOrientationPolicy.shouldFreezeGeometry(ws.orientationMode, ws.displayRotation)) {
            // Rotation freeze: a "follow the app" display is currently rotated, so the resolution keeps
            // being derived from the unrotated geometry. Re-deriving it from the now-landscape host
            // frame changes bounds, which makes the platform reset rotation and bounce back forever.
            ws.markResized(now);
            return;
        }
        boolean specChanged = spec[0] != ws.contentWidth
                || spec[1] != ws.contentHeight || spec[2] != ws.contentDpi;
        ws.contentWidth = spec[0];
        ws.contentHeight = spec[1];
        ws.contentDpi = spec[2];
        ws.markResized(now);
        if (outResizes != null) {
            outResizes.add(new PendingDisplayResize(ws.windowId, spec[0], spec[1], spec[2], specChanged));
        }
    }

    boolean reapplyWindowDpiScaleLocked(
            Collection<WindowSession> sessions, List<PendingDisplayResize> outResizes) {
        int dpiPct = config.getWindowDpiScalePct();
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (WindowSession ws : sessions) {
            boolean isFs = BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation);
            int[] spec = computeWindowSpecLocked(ws.frame, isFs, ws.pkg);
            if (spec[0] != ws.contentWidth || spec[1] != ws.contentHeight || spec[2] != ws.contentDpi) {
                recordDisplaySpecLocked(ws, spec, now, outResizes);
                System.out.println("OPALDESK_WINDOW_DPI_REAPPLIED wid=" + ws.windowId
                        + " pkg=" + ws.pkg + " dpiPct=" + dpiPct
                        + " customDpi=" + config.resolveEffectiveCustomDpi(ws.pkg)
                        + " lock=" + (config.isAppResolutionLocked(ws.pkg) ? 1 : 0)
                        + " buf=" + spec[0] + "x" + spec[1] + "@" + spec[2] + "dpi");
                changed = true;
            }
        }
        return changed;
    }

    boolean reapplyAppDpiLocked(
            Collection<WindowSession> sessions, String pkg, List<PendingDisplayResize> outResizes) {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (WindowSession ws : sessions) {
            if (!pkg.equals(ws.pkg)) continue;
            boolean isFs = BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation);
            int[] spec = computeWindowSpecLocked(ws.frame, isFs, ws.pkg);
            if (spec[0] != ws.contentWidth || spec[1] != ws.contentHeight || spec[2] != ws.contentDpi) {
                recordDisplaySpecLocked(ws, spec, now, outResizes);
                System.out.println("OPALDESK_APP_DPI_REAPPLIED wid=" + ws.windowId
                        + " pkg=" + ws.pkg + " customDpi=" + config.resolveEffectiveCustomDpi(ws.pkg)
                        + " lock=" + (config.isAppResolutionLocked(ws.pkg) ? 1 : 0)
                        + " buf=" + spec[0] + "x" + spec[1] + "@" + spec[2] + "dpi");
                changed = true;
            } else if (ws.resolutionLocked != config.isAppResolutionLocked(ws.pkg)) {
                ws.resolutionLocked = config.isAppResolutionLocked(ws.pkg);
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Re-derives geometry for windows whose rotation just changed. Mirrors what a frame update does,
     * but is driven by the rotation poll: the freeze (or its release) has to be applied even when the
     * host frame itself did not move, and a quarter turn has to swap the window's own shape.
     */
    boolean reapplyRotationGeometryLocked(
            Collection<WindowSession> sessions, java.util.Set<Integer> windowIds, List<PendingDisplayResize> outResizes) {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (WindowSession ws : sessions) {
            if (ws == null || !windowIds.contains(ws.windowId)) continue;
            if (applyRotationShapeLocked(ws)) changed = true;
            boolean isFs = BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation);
            int[] spec = computeWindowSpecLocked(ws.frame, isFs, ws.pkg);
            if (spec[0] != ws.contentWidth || spec[1] != ws.contentHeight || spec[2] != ws.contentDpi) {
                recordDisplaySpecLocked(ws, spec, now, outResizes);
                changed = true;
            }
        }
        return changed;
    }

    /**
     * The window-shape half of issue #8's "follow the app" rotation: while the platform has the
     * display turned a quarter turn the <em>window</em> becomes a landscape box, and the reverse turn
     * puts the remembered upright box back.
     *
     * <p>Why the shape follows the app at all: {@code ROTATES_WITH_CONTENT} gives the app a landscape
     * logical space, so a portrait window around it would letterbox the picture into a pillar. The
     * sibling implementation reached the same conclusion ({@code DesktopView#applyRotation}: "转横屏 =
     * 长高互换，窗口面积不变").
     *
     * <p>Why the box keeps its area instead of being re-laid-out over the work area: swapping the two
     * edges keeps {@code w/h} inverted exactly like the content does, so an unlocked window fills the
     * box and a locked one fits it without a second letterbox - and a window that merely rotated never
     * looks like the user just maximized it (the same reason macdesk rejected "fill the work area").
     *
     * <p>Only a FLOATING box is derived from the user's own rect; fullscreen / maximized / snapped boxes
     * are canvas-derived and stay untouched, exactly like a fullscreen window in the reference
     * implementation ("方向变化但窗口已全屏，保持全屏"). The VirtualDisplay spec is not touched either -
     * {@link #recordDisplaySpecLocked} freezes it for the whole rotated interval.
     */
    private boolean applyRotationShapeLocked(WindowSession ws) {
        boolean landscape = DisplayOrientationPolicy.isQuarterTurnLandscape(ws.displayRotation);
        // 1 <-> 3 are quarter turns of the same orientation: only the texture/pointer matrix changes,
        // the box must not be swapped twice (the reference implementation logs the same decision).
        if (landscape == ws.rotationLandscape) return false;
        ws.rotationLandscape = landscape;
        if (!BridgeProtocol.PRES_FLOATING.equals(ws.presentation)) {
            // No shape was derived from this window's own rect, so there is nothing to give back.
            if (!landscape) ws.preRotationFrame = null;
            System.out.println("OPALDESK_ROTATION_SHAPE wid=" + ws.windowId + " pkg=" + ws.pkg
                    + " rot=" + ws.displayRotation + " landscape=" + (landscape ? 1 : 0)
                    + " pres=" + ws.presentation + " frame=" + describeRect(ws.frame) + " (canvas-derived, kept)");
            return true;
        }
        IntRect before = ws.frame;
        if (landscape) {
            ws.preRotationFrame = before;
            ws.frame = computeRotationSwappedFrameLocked(before);
        } else {
            IntRect upright = ws.preRotationFrame;
            ws.preRotationFrame = null;
            ws.frame = (upright != null && !upright.isEmpty())
                    ? WindowSnapGeometry.clampWindowFrame(upright, config.getCanvasWidth(),
                            config.getCanvasHeight(), config.getCanvasDpi(), config.getTopBarReservedDp())
                    // The bookmark is gone (schedule changed while rotated): swapping back is the same
                    // operation, so the window still returns to a portrait box instead of staying wide.
                    : computeRotationSwappedFrameLocked(before);
        }
        System.out.println("OPALDESK_ROTATION_SHAPE wid=" + ws.windowId + " pkg=" + ws.pkg
                + " rot=" + ws.displayRotation + " landscape=" + (landscape ? 1 : 0)
                + " frame=" + describeRect(before) + "->" + describeRect(ws.frame)
                + " vd=" + ws.contentWidth + "x" + ws.contentHeight + "@" + ws.contentDpi
                + (landscape ? " (swapped)" : " (back to upright)"));
        return true;
    }

    /**
     * Gives the upright box back once the app-driven rotation stops applying to a window (its orientation
     * mode left "follow the app", so the platform will no longer turn that display). The caller keeps the
     * spec in step: the restored box is the one the frozen spec was derived from, so nothing resizes.
     */
    void clearRotationShapeLocked(WindowSession ws) {
        if (ws == null || !ws.rotationLandscape) return;
        IntRect upright = ws.preRotationFrame;
        ws.clearRotationShape();
        if (!BridgeProtocol.PRES_FLOATING.equals(ws.presentation)) return;
        if (upright != null && !upright.isEmpty()) {
            ws.frame = WindowSnapGeometry.clampWindowFrame(upright, config.getCanvasWidth(),
                    config.getCanvasHeight(), config.getCanvasDpi(), config.getTopBarReservedDp());
        }
    }

    /**
     * The landscape shape of a floating box: the two edges swap around the same centre and the area is
     * preserved. A box that no longer fits the work area (a tall strip that became wider than the
     * canvas) is scaled down uniformly - never cropped - and pushed back inside it with its size kept.
     */
    private IntRect computeRotationSwappedFrameLocked(IntRect frame) {
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();
        int topBarInsetDp = config.getTopBarReservedDp();
        IntRect source = (frame != null && !frame.isEmpty())
                ? frame
                : new IntRect(0, 0, DisplayGeometryUtil.MIN_WINDOW_EDGE_PX, DisplayGeometryUtil.MIN_WINDOW_EDGE_PX);
        IntRect work = WindowSnapGeometry.computeWorkArea(canvasW, canvasH, canvasDpi,
                config.getDockReservedBottomDp(), topBarInsetDp,
                config.getDockReservedLeftDp(), config.getDockReservedRightDp());
        int targetW = Math.max(DisplayGeometryUtil.MIN_WINDOW_EDGE_PX, source.height());
        int targetH = Math.max(DisplayGeometryUtil.MIN_WINDOW_EDGE_PX, source.width());
        float fit = Math.min(1f, Math.min(work.width() / (float) targetW, work.height() / (float) targetH));
        targetW = Math.max(1, Math.round(targetW * fit));
        targetH = Math.max(1, Math.round(targetH * fit));
        int centerX = (source.left + source.right) / 2;
        int centerY = (source.top + source.bottom) / 2;
        int left = Math.max(work.left, Math.min(Math.max(work.left, work.right - targetW), centerX - targetW / 2));
        int top = Math.max(work.top, Math.min(Math.max(work.top, work.bottom - targetH), centerY - targetH / 2));
        return WindowSnapGeometry.clampWindowFrame(
                new IntRect(left, top, left + targetW, top + targetH), canvasW, canvasH, canvasDpi, topBarInsetDp);
    }

    /**
     * Re-resolves the spec of every window of {@code pkg} after its "locked resolution" flag or its
     * per-app display override (pinned pixels and/or density) changed.
     */
    boolean reapplyAppResolutionLockLocked(
            Collection<WindowSession> sessions, String pkg, List<PendingDisplayResize> outResizes) {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (WindowSession ws : sessions) {
            if (!pkg.equals(ws.pkg)) continue;
            // The presentation, not a constant: unlocking a fullscreen window has to fall back to the
            // fullscreen spec (1:1 with the canvas). Passing `false` here re-derived the *floating*
            // spec instead, so the window shrank to a scaled buffer after every unlock.
            boolean isFs = BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation);
            int[] spec = computeWindowSpecLocked(ws.frame, isFs, ws.pkg);
            boolean lockChanged = ws.resolutionLocked != config.isAppResolutionLocked(ws.pkg);
            if (spec[0] != ws.contentWidth || spec[1] != ws.contentHeight || spec[2] != ws.contentDpi) {
                recordDisplaySpecLocked(ws, spec, now, outResizes);
                changed = true;
            } else if (lockChanged) {
                ws.resolutionLocked = config.isAppResolutionLocked(ws.pkg);
                changed = true;
            }
            System.out.println("OPALDESK_APP_RES_LOCK_REAPPLIED wid=" + ws.windowId
                    + " pkg=" + ws.pkg
                    + " lock=" + (config.isAppResolutionLocked(ws.pkg) ? 1 : 0)
                    + " fs=" + (isFs ? 1 : 0)
                    + " vdSrc=" + config.describeWindowSpecSource(ws.pkg)
                    + " buf=" + spec[0] + "x" + spec[1] + "@" + spec[2] + "dpi");
        }
        return changed;
    }

    void applyFrameUpdateLocked(
            Collection<WindowSession> sessions,
            WindowSession ws,
            int left,
            int top,
            int right,
            int bottom,
            String presentation,
            List<PendingDisplayResize> outResizes) {
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();

        String nextPres = (presentation != null && !presentation.isEmpty())
                ? presentation : BridgeProtocol.PRES_FLOATING;
        if (BridgeProtocol.PRES_STAGE_AREA.equals(nextPres)) {
            if (ws.preStageFrame == null) {
                ws.preStageFrame = ws.frame;
                ws.preStageRestoreFrame = ws.restoreFrame;
                ws.preStagePresentation = ws.presentation;
            }
            IntRect stage = WindowSnapGeometry.clampWindowFrame(
                    new IntRect(left, top, right, bottom), canvasW, canvasH, canvasDpi,
                    config.getTopBarReservedDp());
            applyStageFrameLocked(ws, stage, BridgeProtocol.PRES_FLOATING, outResizes);
            return;
        }
        if (BridgeProtocol.PRES_STAGE_RESTORE.equals(nextPres)) {
            if (ws.preStageFrame == null) return;
            IntRect original = WindowSnapGeometry.clampWindowFrame(ws.preStageFrame,
                    canvasW, canvasH, canvasDpi, config.getTopBarReservedDp());
            String originalPresentation = ws.preStagePresentation;
            if (!BridgeProtocol.PRES_FLOATING.equals(originalPresentation)) {
                original = WindowSnapGeometry.computeSnapFrame(originalPresentation, canvasW, canvasH,
                        canvasDpi, config.getDockReservedBottomDp(), config.getTopBarReservedDp(),
                        config.getDockReservedLeftDp(), config.getDockReservedRightDp());
            }
            ws.restoreFrame = ws.preStageRestoreFrame;
            ws.preStageFrame = null;
            ws.preStageRestoreFrame = null;
            ws.preStagePresentation = null;
            applyStageFrameLocked(ws, original, originalPresentation, outResizes);
            rememberWindowBoundsLocked(ws);
            return;
        }
        if (BridgeProtocol.PRES_FLOATING.equals(ws.presentation)
                && !BridgeProtocol.PRES_FLOATING.equals(nextPres)) {
            ws.restoreFrame = ws.frame;
        }

        int topBarInsetDp = config.getTopBarReservedDp();
        IntRect nextFrame;
        if (!BridgeProtocol.PRES_FLOATING.equals(nextPres)) {
            nextFrame = WindowSnapGeometry.computeSnapFrame(
                    nextPres, canvasW, canvasH, canvasDpi, config.getDockReservedBottomDp(), topBarInsetDp,
                    config.getDockReservedLeftDp(), config.getDockReservedRightDp());
        } else {
            nextFrame = WindowSnapGeometry.clampWindowFrame(
                    new IntRect(left, top, right, bottom), canvasW, canvasH, canvasDpi, topBarInsetDp);
            ws.restoreFrame = nextFrame;
        }

        boolean wasFullscreen = BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation);
        boolean nextFullscreen = BridgeProtocol.PRES_FULLSCREEN.equals(nextPres);
        // Both fullscreen entry routes must bookmark. The title bar uses WIN_ACTION_TOGGLE_FULLSCREEN,
        // while a client push (context menu, quick layout, automation) arrives as a frame update whose
        // presentation is FULLSCREEN; without the bookmark the second route would exit fullscreen into
        // `restoreFrame` - the same box in most cases, but not after a maximize/snap detour.
        if (!wasFullscreen && nextFullscreen && ws.preFullscreenFrame == null) {
            ws.preFullscreenFrame = ws.frame;
            ws.preFullscreenPresentation = ws.presentation;
        }
        boolean sizeChanged = nextFrame.width() != ws.frame.width()
                || nextFrame.height() != ws.frame.height()
                || wasFullscreen != nextFullscreen;
        ws.frame = nextFrame;
        // A user gesture on a window whose landscape shape is currently derived from the rotation wins
        // over the box remembered for the reverse turn: the bookmark is re-derived from the rect the user
        // just chose, so returning to portrait swaps *their* window back instead of a stale one.
        if (ws.rotationLandscape && BridgeProtocol.PRES_FLOATING.equals(nextPres)) {
            ws.preRotationFrame = computeRotationSwappedFrameLocked(nextFrame);
        }
        // setPresentation() drops the fullscreen restore bookmark as soon as the window is no longer
        // fullscreen: a frame update is a legitimate way out of fullscreen (stage enter, client push),
        // and a bookmark kept past that point would describe a presentation the window no longer has.
        ws.setPresentation(nextPres);
        long now = System.currentTimeMillis();
        focusWindowLocked(sessions, ws, now);

        if (sizeChanged) {
            int[] spec = computeWindowSpecLocked(nextFrame, nextFullscreen, ws.pkg);
            recordDisplaySpecLocked(ws, spec, now, outResizes);
        }
        rememberWindowBoundsLocked(ws);
    }

    private void applyStageFrameLocked(WindowSession ws, IntRect frame, String presentation,
            List<PendingDisplayResize> outResizes) {
        boolean fullscreen = BridgeProtocol.PRES_FULLSCREEN.equals(presentation);
        boolean changed = frame.width() != ws.frame.width() || frame.height() != ws.frame.height()
                || fullscreen != BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation);
        ws.frame = frame;
        ws.setPresentation(presentation);
        if (changed) {
            int[] spec = computeWindowSpecLocked(frame, fullscreen, ws.pkg);
            recordDisplaySpecLocked(ws, spec, System.currentTimeMillis(), outResizes);
        }
    }

    /**
     * Re-lays out every open window for a canvas whose size just changed (device rotation, dock change).
     *
     * <p>This is the compositing layer, not the app-direction layer: it answers "the canvas is now
     * another size", so it runs for <em>every</em> window, floating ones and {@code ORIENTATION_IGNORE}
     * ones included. Layout-managed windows (fullscreen / maximized / {@code SNAP_*}) are re-derived
     * from the new canvas with {@link WindowSnapGeometry#computeSnapFrame} - the same algorithm the
     * snap and maximize actions use - and floating windows are contained with
     * {@link WindowSnapGeometry#refitFrameForCanvas}.
     *
     * <p>Nothing else moves. {@code presentation}, {@code orientationRequest}, {@code orientationMode},
     * the rotation-derived shape and the fullscreen / maximize bookmarks stay exactly as they were, so
     * a canvas change can never turn an ignore-mode window into a landscape/portrait app window; only
     * {@link #recordDisplaySpecLocked} follows a size change, through the same atomic
     * {@code VirtualDisplay.resize()} every other frame path uses.
     *
     * @return how many window frames were actually rewritten ({@code 0} when the canvas change does
     *         not move anything), so the caller can decide whether a scene push is even needed.
     */
    int refitWindowsForCanvasChangeLocked(
            Collection<WindowSession> sessions, List<PendingDisplayResize> outResizes) {
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();
        int topBarInsetDp = config.getTopBarReservedDp();
        long now = System.currentTimeMillis();
        int moved = 0;
        for (WindowSession ws : sessions) {
            if (ws.frame == null || ws.frame.isEmpty()) continue;
            IntRect next;
            if (BridgeProtocol.PRES_FLOATING.equals(ws.presentation)) {
                next = WindowSnapGeometry.refitFrameForCanvas(
                        ws.frame, canvasW, canvasH, canvasDpi, topBarInsetDp);
            } else {
                next = WindowSnapGeometry.computeSnapFrame(ws.presentation, canvasW, canvasH, canvasDpi,
                        config.getDockReservedBottomDp(), topBarInsetDp,
                        config.getDockReservedLeftDp(), config.getDockReservedRightDp());
            }
            if (next.left == ws.frame.left && next.top == ws.frame.top
                    && next.right == ws.frame.right && next.bottom == ws.frame.bottom) continue;
            boolean sizeChanged = next.width() != ws.frame.width() || next.height() != ws.frame.height();
            ws.frame = next;
            if (sizeChanged) {
                int[] spec = computeWindowSpecLocked(
                        next, BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation), ws.pkg);
                recordDisplaySpecLocked(ws, spec, now, outResizes);
            }
            moved++;
        }
        return moved;
    }

    void applyToggleMaximizeLocked(
            Collection<WindowSession> sessions, WindowSession ws, long now, List<PendingDisplayResize> outResizes) {
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();
        int dockInsetDp = config.getDockReservedBottomDp();
        int topBarInsetDp = config.getTopBarReservedDp();
        if (BridgeProtocol.PRES_MAXIMIZED.equals(ws.presentation)
                || BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation)) {
            // "Maximize" pressed while fullscreen restores down to the floating frame. The fullscreen
            // bookmark is dropped with the presentation, and `restoreFrame` is exactly the frame the
            // bookmark would have pointed at for a window that was floating before it went fullscreen.
            ws.setPresentation(BridgeProtocol.PRES_FLOATING);
            ws.frame = (ws.restoreFrame != null && !ws.restoreFrame.isEmpty())
                    ? WindowSnapGeometry.clampWindowFrame(ws.restoreFrame, canvasW, canvasH, canvasDpi, topBarInsetDp)
                    : WindowSnapGeometry.computeInitialWindowFrame(
                            0, canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp,
                            config.getDockReservedLeftDp(), config.getDockReservedRightDp());
        } else {
            if (BridgeProtocol.PRES_FLOATING.equals(ws.presentation)) {
                ws.restoreFrame = ws.frame;
            }
            ws.setPresentation(BridgeProtocol.PRES_MAXIMIZED);
            ws.frame = WindowSnapGeometry.computeSnapFrame(
                    BridgeProtocol.PRES_MAXIMIZED, canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp,
                    config.getDockReservedLeftDp(), config.getDockReservedRightDp());
        }
        int[] spec = computeWindowSpecLocked(ws.frame, false, ws.pkg);
        recordDisplaySpecLocked(ws, spec, now, outResizes);
        rememberWindowBoundsLocked(ws);
        focusWindowLocked(sessions, ws, now);
    }

    /**
     * The fullscreen / restore-window round trip.
     *
     * <p>Fullscreen is a <b>render-layer</b> state, never a rewrite of the parameter layer: entering it
     * does not touch the user's render scale percentage, the "lock resolution" flag, the per-app pinned
     * pixels or the custom DPI. It only swaps the window frame to the canvas and lets the one spec
     * resolver ({@link #computeWindowSpecLocked}) re-run with {@code fullscreen=true}, so:
     * <ul>
     *   <li>unlocked window → the buffer becomes 1:1 with the presentation surface (chrome header
     *       stripped), while the density keeps walking {@code per-app scale % > global};</li>
     *   <li>locked / pixel-pinned window → the buffer does not move at all and the host only letterboxes
     *       it, which is the issue #7 semantics the user set the switch for;</li>
     *   <li>a custom DPI is identical in both states, because density is decoupled from pixels.</li>
     * </ul>
     *
     * <p>Leaving fullscreen returns the pre-fullscreen frame, presentation and spec through the same
     * single resolver: one atomic {@code VirtualDisplay.resize()}, no display rebuild and no app
     * restart (recreating the display would migrate the task back onto Display 0).
     */
    boolean applyAppOrientationLocked(WindowSession ws, int direction, long now,
            List<PendingDisplayResize> pending) {
        if (ws.preStageFrame != null) return false;
        boolean floating = BridgeProtocol.PRES_FLOATING.equals(ws.presentation);
        boolean fullscreen = BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation);
        boolean maximized = BridgeProtocol.PRES_MAXIMIZED.equals(ws.presentation);
        if (!floating && !fullscreen && !maximized) return false;
        if (direction == AppOrientationPolicy.KEEP) return false;
        if (!floating) {
            int cw = config.getCanvasWidth(), ch = config.getCanvasHeight(), dpi = config.getCanvasDpi();
            IntRect base = WindowSnapGeometry.computeSnapFrame(ws.presentation, cw, ch, dpi,
                    config.getDockReservedBottomDp(), config.getTopBarReservedDp(),
                    config.getDockReservedLeftDp(), config.getDockReservedRightDp());
            IntRect next = base;
            int[] baseSpec = computeWindowSpecLocked(base, fullscreen, ws.pkg);
            if (direction != AppOrientationPolicy.FREE
                    && (baseSpec[1] > baseSpec[0]) != (direction == AppOrientationPolicy.PORTRAIT)) {
                int header = fullscreen ? 0 : DisplayGeometryUtil.dpToPx(DisplayGeometryUtil.WINDOW_CHROME_HEADER_DP, dpi);
                float aspect = direction == AppOrientationPolicy.PORTRAIT ? 9f / 16f : 16f / 9f;
                int width = Math.min(base.width(), Math.round(Math.max(1, base.height() - header) * aspect));
                int height = Math.min(base.height(), Math.round(width / aspect) + header);
                int x = base.left + (base.width() - width) / 2;
                int y = base.top + (base.height() - height) / 2;
                next = new IntRect(x, y, x + width, y + height);
            }
            int[] spec = computeWindowSpecLocked(next, fullscreen, ws.pkg);
            if (ws.frame.left == next.left && ws.frame.top == next.top
                    && ws.frame.right == next.right && ws.frame.bottom == next.bottom
                    && ws.contentWidth == spec[0] && ws.contentHeight == spec[1] && ws.contentDpi == spec[2]) return false;
            ws.frame = next;
            recordDisplaySpecLocked(ws, spec, now, pending);
            return true;
        }
        IntRect base = ws.preAutoOrientationFrame == null ? ws.frame : ws.preAutoOrientationFrame;
        int[] baseSpec = computeWindowSpecLocked(base, false, ws.pkg);
        boolean basePortrait = baseSpec[1] > baseSpec[0];
        boolean restore = direction == AppOrientationPolicy.FREE
                || (direction == AppOrientationPolicy.PORTRAIT && basePortrait)
                || (direction == AppOrientationPolicy.LANDSCAPE && !basePortrait);
        if (restore) {
            if (ws.preAutoOrientationFrame == null) return false;
            ws.frame = WindowSnapGeometry.clampWindowFrame(base, config.getCanvasWidth(),
                    config.getCanvasHeight(), config.getCanvasDpi(), config.getTopBarReservedDp());
            ws.preAutoOrientationFrame = null;
        } else {
            boolean wantPortrait = direction == AppOrientationPolicy.PORTRAIT;
            if (ws.preAutoOrientationFrame != null && (ws.contentHeight > ws.contentWidth) == wantPortrait) return false;
            int cw = config.getCanvasWidth(), ch = config.getCanvasHeight(), dpi = config.getCanvasDpi();
            int bottom = config.getDockReservedBottomDp(), top = config.getTopBarReservedDp();
            int left = config.getDockReservedLeftDp(), right = config.getDockReservedRightDp();
            IntRect work = WindowSnapGeometry.computeWorkArea(cw, ch, dpi, bottom, top, left, right);
            IntRect preset = WindowSnapGeometry.computeInitialWindowFrame(0, cw, ch, dpi, bottom, top, left, right,
                    wantPortrait ? WindowSnapGeometry.PRESET_PORTRAIT : WindowSnapGeometry.PRESET_DESKTOP);
            int x = Math.max(work.left, Math.min(work.right - preset.width(), (base.left + base.right - preset.width()) / 2));
            int y = Math.max(work.top, Math.min(work.bottom - preset.height(), (base.top + base.bottom - preset.height()) / 2));
            IntRect candidate = new IntRect(x, y, x + preset.width(), y + preset.height());
            int[] spec = computeWindowSpecLocked(candidate, false, ws.pkg);
            if ((spec[1] > spec[0]) != wantPortrait) return false;
            ws.preAutoOrientationFrame = base;
            ws.frame = candidate;
        }
        // No focus change and no persistent bounds write for automatic adjustments.
        recordDisplaySpecLocked(ws, computeWindowSpecLocked(ws.frame, false, ws.pkg), now, pending);
        return true;
    }

    void applyToggleFullscreenLocked(
            Collection<WindowSession> sessions, WindowSession ws, long now, List<PendingDisplayResize> outResizes) {
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();
        boolean enterFs = !BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation);
        IntRect preFrame = ws.frame;
        String prePresentation = ws.presentation;
        int preZoomPct = config.resolveEffectiveWindowScalePct(ws.pkg);
        if (enterFs) {
            ws.preFullscreenFrame = ws.frame;
            ws.preFullscreenPresentation = ws.presentation;
            if (BridgeProtocol.PRES_FLOATING.equals(ws.presentation)) {
                ws.restoreFrame = ws.frame;
            }
            ws.setPresentation(BridgeProtocol.PRES_FULLSCREEN);
            ws.frame = DisplayGeometryUtil.computeSnapFrame(
                    BridgeProtocol.PRES_FULLSCREEN, canvasW, canvasH, canvasDpi);
        } else {
            restoreFromFullscreenLocked(ws, canvasW, canvasH, canvasDpi);
        }
        int[] spec = computeWindowSpecLocked(ws.frame, enterFs, ws.pkg);
        recordDisplaySpecLocked(ws, spec, now, outResizes);
        // Same persistence rule as maximize/snap: the snapshot records the restore frame, so a window
        // that is fullscreen when it closes comes back at the size it would restore to (#4).
        rememberWindowBoundsLocked(ws);
        noteFullscreenToggleLocked(ws, enterFs, preFrame, prePresentation, preZoomPct, spec);
        focusWindowLocked(sessions, ws, now);
    }

    /**
     * One anchor per fullscreen transition. Without it "fullscreen rewrote my zoom / lock" and "restore
     * came back at the wrong size" cannot be told apart from a scene dump: the line carries the frame
     * and presentation on both sides, the render scale percentage (which must never move), the resolved
     * VirtualDisplay spec and the tier that produced it.
     */
    private void noteFullscreenToggleLocked(
            WindowSession ws, boolean enter, IntRect preFrame, String prePresentation,
            int preZoomPct, int[] spec) {
        System.out.println("OPALDESK_FS " + (enter ? "enter" : "exit")
                + " win=" + ws.windowId
                + " pre=" + describeRect(preFrame) + "@" + prePresentation
                + " post=" + describeRect(ws.frame) + "@" + ws.presentation
                + " zoom=" + preZoomPct + "->" + config.resolveEffectiveWindowScalePct(ws.pkg)
                + " vd=" + spec[0] + "x" + spec[1] + "@" + spec[2] + "dpi"
                + " lock=" + (config.isAppResolutionLocked(ws.pkg) ? 1 : 0)
                + " src=" + config.describeWindowSpecSource(ws.pkg));
    }

    private static String describeRect(IntRect rect) {
        return (rect == null) ? "none" : rect.left + "," + rect.top + "," + rect.right + "," + rect.bottom;
    }

    void applyToggleOrientationLocked(
            Collection<WindowSession> sessions, WindowSession ws, long now, List<PendingDisplayResize> outResizes) {
        boolean currentlyPortrait = ws.contentHeight > ws.contentWidth;
        boolean toPortrait = !currentlyPortrait;
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();
        ws.setPresentation(BridgeProtocol.PRES_FLOATING);
        ws.frame = computeRotatedWindowFrameLocked(ws.frame, toPortrait, canvasW, canvasH, canvasDpi);
        ws.restoreFrame = ws.frame;
        int[] spec = computeWindowSpecLocked(ws.frame, false, ws.pkg);
        recordDisplaySpecLocked(ws, spec, now, outResizes);
        rememberWindowBoundsLocked(ws);
        focusWindowLocked(sessions, ws, now);
    }

    boolean exitFullscreenIfActiveLocked(
            Collection<WindowSession> sessions, List<PendingDisplayResize> outResizes) {
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();
        long now = System.currentTimeMillis();
        boolean restoredAny = false;
        for (WindowSession ws : sessions) {
            if (ws.isMinimized() || !BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation)) continue;
            restoreFromFullscreenLocked(ws, canvasW, canvasH, canvasDpi);
            int[] spec = computeWindowSpecLocked(ws.frame, false, ws.pkg);
            recordDisplaySpecLocked(ws, spec, now, outResizes);
            focusWindowLocked(sessions, ws, now);
            restoredAny = true;
        }
        return restoredAny;
    }

    /**
     * The exit side of the fullscreen round trip: the window returns to the frame and presentation it
     * had before entering fullscreen (a snap/maximize presentation is re-derived from the live canvas,
     * so a workspace change made while fullscreen cannot restore an off-screen frame). The VirtualDisplay
     * spec is then re-resolved by the caller through the same resolver that produced it in every other
     * state, so nothing has to be remembered about the spec itself.
     */
    void restoreFromFullscreenLocked(WindowSession ws, int canvasW, int canvasH, int canvasDpi) {
        String prevPres = (ws.preFullscreenPresentation != null
                && !ws.preFullscreenPresentation.isEmpty()
                && !BridgeProtocol.PRES_FULLSCREEN.equals(ws.preFullscreenPresentation))
                ? ws.preFullscreenPresentation : BridgeProtocol.PRES_FLOATING;
        int dockInsetDp = config.getDockReservedBottomDp();
        int topBarInsetDp = config.getTopBarReservedDp();
        // The frame has to be resolved while the bookmark is still readable: setPresentation() drops it
        // the moment the window stops being fullscreen.
        IntRect restored;
        if (!BridgeProtocol.PRES_FLOATING.equals(prevPres)) {
            restored = WindowSnapGeometry.computeSnapFrame(
                    prevPres, canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp,
                    config.getDockReservedLeftDp(), config.getDockReservedRightDp());
        } else {
            IntRect target = (ws.preFullscreenFrame != null && !ws.preFullscreenFrame.isEmpty())
                    ? ws.preFullscreenFrame : ws.restoreFrame;
            restored = (target != null && !target.isEmpty())
                    ? WindowSnapGeometry.clampWindowFrame(target, canvasW, canvasH, canvasDpi, topBarInsetDp)
                    : WindowSnapGeometry.computeInitialWindowFrame(
                            0, canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp,
                            config.getDockReservedLeftDp(), config.getDockReservedRightDp());
        }
        ws.setPresentation(prevPres);
        ws.frame = restored;
    }

    void restoreFullscreenBeforeMinimizeLocked(WindowSession ws) {
        if (!BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation)) return;
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();
        int topBarInsetDp = config.getTopBarReservedDp();
        // Minimizing a fullscreen window hides the restore frame the user will see when they click it
        // again, so the window is brought back to it before the surface goes away.
        ws.setPresentation(BridgeProtocol.PRES_FLOATING);
        ws.frame = (ws.restoreFrame != null && !ws.restoreFrame.isEmpty())
                ? WindowSnapGeometry.clampWindowFrame(ws.restoreFrame, canvasW, canvasH, canvasDpi, topBarInsetDp)
                : WindowSnapGeometry.computeInitialWindowFrame(
                        0, canvasW, canvasH, canvasDpi, config.getDockReservedBottomDp(), topBarInsetDp,
                        config.getDockReservedLeftDp(), config.getDockReservedRightDp());
        int[] spec = computeWindowSpecLocked(ws.frame, false, ws.pkg);
        ws.contentWidth = spec[0];
        ws.contentHeight = spec[1];
        ws.contentDpi = spec[2];
    }

    /**
     * Persists the geometry a window will come back to, which is <em>not</em> always its current frame.
     *
     * <p>The rule, identical for every non-floating presentation:
     * <ul>
     *   <li><b>FLOATING</b> - the live frame is the restore frame.</li>
     *   <li><b>MAXIMIZED / SNAP_*</b> - the remembered rect is the floating {@code restoreFrame} (the
     *       snap box is re-derived from the canvas on restore anyway) together with the snap
     *       presentation, so the window reopens maximized/snapped <em>and</em> still restores down to
     *       the size the user had it at.</li>
     *   <li><b>FULLSCREEN</b> - fullscreen is a render-layer state, so the snapshot stores exactly what a
     *       live "exit fullscreen" would restore: the pre-fullscreen presentation plus its restore
     *       frame. Writing the fullscreen box with a FLOATING presentation instead - which is what this
     *       method used to do for a window that was maximized or snapped before it went fullscreen -
     *       silently demoted the window one tier down at the next start.</li>
     * </ul>
     *
     * <p><b>Is the fullscreen state itself remembered? No.</b> A package that was closed while fullscreen
     * reopens in its restore state, exactly like pressing "exit fullscreen". This is deliberate: the
     * persisted rect is a ratio of the workspace, and restoring it as a fullscreen box would make an
     * immersive window unavoidable after every restart.
     */
    void rememberWindowBoundsLocked(WindowSession ws) {
        if (ws == null) return;
        if (ws.preStageFrame != null) return;
        boolean fullscreen = BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation);
        String presToSave = fullscreen ? preFullscreenPresentationLocked(ws) : ws.presentation;
        IntRect rectToSave;
        if (BridgeProtocol.PRES_FULLSCREEN.equals(presToSave)) {
            // Defensive: a fullscreen presentation with no bookmark (a restore taken while the frame
            // still was fullscreen) must never persist the fullscreen box.
            rectToSave = firstUsableFrame(ws.restoreFrame, ws.frame);
        } else if (BridgeProtocol.PRES_FLOATING.equals(presToSave)) {
            rectToSave = fullscreen ? firstUsableFrame(ws.preFullscreenFrame, ws.restoreFrame, ws.frame) : ws.frame;
        } else {
            rectToSave = firstUsableFrame(ws.restoreFrame, ws.frame);
        }
        // The landscape shape of a rotated "follow the app" window is derived from the upright box, so it
        // must never reach the bounds file: reopening a window at the derived size and rotating again
        // would hand the app a portrait box while it asks for landscape (see WindowSession#uprightFrame).
        if (ws.rotationLandscape) rectToSave = firstUsableFrame(ws.preRotationFrame, rectToSave);
        // An automatic "follow the app" refit derives a box the user never chose, so it must never reach
        // the bounds file: reopening at the derived size and rotating again would hand the app the wrong
        // shape on the next launch.
        if (ws.preAutoOrientationFrame != null) rectToSave = ws.preAutoOrientationFrame;
        config.rememberWindowBounds(
                ws.pkg, ws.userId, rectToSave,
                config.getCanvasWidth(), config.getCanvasHeight(), presToSave);
    }

    /**
     * Writes the baseline window snapshot the first time a window of this desktop takes focus, i.e. the
     * moment a window appears. Without it an App the user opened once and never dragged had no record at
     * all, so reopening it fell back to the position cascade instead of the position it was last seen at.
     */
    private void recordBaselineWindowSnapshotLocked(WindowSession ws) {
        if (ws == null || ws.preStageFrame != null) return;
        if (!baselineSnapshottedWindowIds.add(ws.windowId)) return;
        config.rememberWindowBaseline(
                ws.pkg, ws.userId, savedFrameLocked(ws),
                config.getCanvasWidth(), config.getCanvasHeight(), ws.presentation);
    }

    /** The rect the bounds file remembers: the floating frame, or the pre-snap/pre-fullscreen restore frame. */
    private static IntRect savedFrameLocked(WindowSession ws) {
        return BridgeProtocol.PRES_FLOATING.equals(ws.presentation)
                ? ws.uprightFrame()
                : (ws.restoreFrame != null && !ws.restoreFrame.isEmpty() ? ws.restoreFrame : ws.frame);
    }

    /** The presentation a live "exit fullscreen" would restore, {@code FLOATING} when unknown. */
    private static String preFullscreenPresentationLocked(WindowSession ws) {
        String prev = ws.preFullscreenPresentation;
        return (prev != null && !prev.isEmpty() && !BridgeProtocol.PRES_FULLSCREEN.equals(prev))
                ? prev : BridgeProtocol.PRES_FLOATING;
    }

    private static IntRect firstUsableFrame(IntRect... candidates) {
        for (IntRect candidate : candidates) {
            if (candidate != null && !candidate.isEmpty()) return candidate;
        }
        return null;
    }

    private IntRect computeRotatedWindowFrameLocked(
            IntRect currentFrame, boolean toPortrait, int canvasW, int canvasH, int canvasDpi) {
        int cw = Math.max(360, canvasW);
        int ch = Math.max(360, canvasH);
        int topBarInsetDp = config.getTopBarReservedDp();
        int topSafe = DisplayGeometryUtil.dpToPx(topBarInsetDp, canvasDpi);
        int dockInsetDp = config.getDockReservedBottomDp();
        int bottomSafe = DisplayGeometryUtil.dpToPx(dockInsetDp <= 0 ? 4 : dockInsetDp, canvasDpi);
        int usableH = Math.max(260, ch - topSafe - bottomSafe - 16);
        int usableW = Math.max(300, cw - 24);
        int targetW, targetH;
        if (toPortrait) {
            targetH = Math.min(usableH, Math.round(usableH * 0.96f));
            targetW = Math.round(targetH * 9f / 16f);
            if (targetW > usableW) {
                targetW = usableW;
                targetH = Math.min(usableH, Math.round(targetW * 16f / 9f));
            }
            if (targetW < 340) targetW = Math.min(usableW, 340);
        } else {
            targetW = Math.min(usableW, Math.round(usableW * 0.78f));
            targetH = Math.min(usableH, Math.round(targetW * 10f / 16f));
            if (targetH > usableH) {
                targetH = usableH;
                targetW = Math.min(usableW, Math.round(targetH * 16f / 10f));
            }
        }
        int cx = (currentFrame != null && !currentFrame.isEmpty())
                ? (currentFrame.left + currentFrame.right) / 2 : cw / 2;
        int cy = (currentFrame != null && !currentFrame.isEmpty())
                ? (currentFrame.top + currentFrame.bottom) / 2 : topSafe + usableH / 2;
        int left = cx - targetW / 2;
        int top = cy - targetH / 2;
        return WindowSnapGeometry.clampWindowFrame(
                new IntRect(left, top, left + targetW, top + targetH), cw, ch, canvasDpi, topBarInsetDp);
    }

    void focusWindowLocked(Collection<WindowSession> sessions, WindowSession target, long nowMs) {
        recordBaselineWindowSnapshotLocked(target);
        int maxZ = Integer.MIN_VALUE;
        for (WindowSession ws : sessions) {
            if (ws.zOrder > maxZ) maxZ = ws.zOrder;
            ws.focused = (ws == target);
        }
        boolean alreadyStrictlyTop = target.zOrder > 0 && target.zOrder >= maxZ;
        if (alreadyStrictlyTop) {
            for (WindowSession ws : sessions) {
                if (ws != target && ws.zOrder >= target.zOrder) {
                    alreadyStrictlyTop = false;
                    break;
                }
            }
        }
        if (!alreadyStrictlyTop) {
            target.zOrder = nextZOrder++;
        }
        target.lastActiveAtMs = nowMs;
    }

    void promoteTopVisibleFocusLocked(Collection<WindowSession> sessions, long nowMs) {
        WindowSession top = null;
        for (WindowSession ws : sessions) {
            if (ws.isMinimized()) {
                ws.focused = false;
                continue;
            }
            if (top == null || ws.zOrder > top.zOrder) top = ws;
        }
        for (WindowSession ws : sessions) {
            ws.focused = (top != null && ws == top);
        }
        if (top != null) top.lastActiveAtMs = nowMs;
    }

    boolean snapFocusedWindowLocked(
            Collection<WindowSession> sessions, boolean leftHalf, long nowMs, List<PendingDisplayResize> outResizes) {
        WindowSession target = resolveFocusedOrTopVisibleLocked(sessions);
        if (target == null) return false;
        String pres = leftHalf ? BridgeProtocol.PRES_SNAP_LEFT : BridgeProtocol.PRES_SNAP_RIGHT;
        applySnapPresetLocked(target, pres, outResizes);
        focusWindowLocked(sessions, target, nowMs);
        return true;
    }

    boolean applyQuickSplitTwoLocked(
            Collection<WindowSession> sessions, long nowMs, List<PendingDisplayResize> outResizes) {
        List<WindowSession> visible = collectVisibleWindowsLocked(sessions);
        if (visible.isEmpty()) return false;
        visible.sort((a, b) -> {
            if (a.focused != b.focused) return a.focused ? -1 : 1;
            int zCmp = Integer.compare(b.zOrder, a.zOrder);
            return (zCmp != 0) ? zCmp : Integer.compare(b.windowId, a.windowId);
        });
        WindowSession primary = visible.get(0);
        applySnapPresetLocked(primary, BridgeProtocol.PRES_SNAP_LEFT, outResizes);
        if (visible.size() >= 2) {
            WindowSession secondary = visible.get(1);
            applySnapPresetLocked(secondary, BridgeProtocol.PRES_SNAP_RIGHT, outResizes);
            focusWindowLocked(sessions, secondary, nowMs);
        }
        focusWindowLocked(sessions, primary, nowMs);
        return true;
    }

    boolean switchNextWindowLocked(Collection<WindowSession> sessions, long nowMs) {
        List<WindowSession> visible = collectVisibleWindowsLocked(sessions);
        if (visible.isEmpty()) return false;
        visible.sort(Comparator.comparingInt(w -> w.windowId));
        WindowSession current = resolveFocusedOrTopVisibleLocked(sessions);
        int nextIdx = 0;
        if (current != null && visible.size() > 1) {
            int curIdx = visible.indexOf(current);
            if (curIdx >= 0) {
                nextIdx = (curIdx + 1) % visible.size();
            }
        }
        WindowSession next = visible.get(nextIdx);
        if (next.isHibernated()) {
            next.state = BridgeProtocol.STATE_LIVE;
        }
        focusWindowLocked(sessions, next, nowMs);
        return true;
    }

    private void applySnapPresetLocked(
            WindowSession ws, String snapPresentation, List<PendingDisplayResize> outResizes) {
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();
        if (BridgeProtocol.PRES_FLOATING.equals(ws.presentation)) {
            ws.restoreFrame = ws.frame;
        }
        ws.setPresentation(snapPresentation);
        ws.frame = WindowSnapGeometry.computeSnapFrame(
                snapPresentation, canvasW, canvasH, canvasDpi,
                config.getDockReservedBottomDp(), config.getTopBarReservedDp(),
                config.getDockReservedLeftDp(), config.getDockReservedRightDp());
        int[] spec = computeWindowSpecLocked(ws.frame, false, ws.pkg);
        recordDisplaySpecLocked(ws, spec, System.currentTimeMillis(), outResizes);
        rememberWindowBoundsLocked(ws);
    }

    private static List<WindowSession> collectVisibleWindowsLocked(Collection<WindowSession> sessions) {
        List<WindowSession> visible = new ArrayList<>();
        for (WindowSession ws : sessions) {
            if (ws != null && !ws.isMinimized()) visible.add(ws);
        }
        return visible;
    }

    private static WindowSession resolveFocusedOrTopVisibleLocked(Collection<WindowSession> sessions) {
        WindowSession top = null;
        for (WindowSession ws : sessions) {
            if (ws == null || ws.isMinimized()) continue;
            if (ws.focused) return ws;
            if (top == null || ws.zOrder > top.zOrder) top = ws;
        }
        return top;
    }
}
