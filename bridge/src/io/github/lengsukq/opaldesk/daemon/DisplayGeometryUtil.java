package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.compositor.WindowProfile;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

/**
 * Pure Java 11 geometry math for the Universal Per-Window Compositor:
 * dimension alignment, DPI clamping, work-area constraints, cascade placement, and snap zones.
 */
public final class DisplayGeometryUtil {
    public static final int MIN_WINDOW_EDGE_PX = 260;
    public static final int MAX_WINDOW_EDGE_PX = 4096;
    public static final int MIN_LONG_EDGE = 640;
    public static final int MIN_SHORT_EDGE = 480;
    public static final int MAX_ENCODER_LONG_EDGE = 4096;
    public static final int MAX_ENCODER_SHORT_EDGE = 2160;
    public static final int MIN_DPI = 120;
    public static final int MAX_DPI = 560;
    public static final float MIN_FPS = 24.0f;
    public static final float MAX_FPS = 165.0f;

    public static final int TOP_BAR_HEIGHT_DP = 0;
    public static final int WINDOW_CHROME_HEADER_DP = 36;
    public static final int DOCK_RESERVED_BOTTOM_DP = 70;
    public static final int SNAP_GAP_DP = 8;

    private DisplayGeometryUtil() {}

    public static final class IntRect {
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        public IntRect(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = Math.max(left, right);
            this.bottom = Math.max(top, bottom);
        }

        public int width() {
            return Math.max(0, right - left);
        }

        public int height() {
            return Math.max(0, bottom - top);
        }

        public boolean isEmpty() {
            return width() <= 0 || height() <= 0;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof IntRect)) return false;
            IntRect r = (IntRect) o;
            return left == r.left && top == r.top && right == r.right && bottom == r.bottom;
        }

        @Override
        public int hashCode() {
            int res = left;
            res = 31 * res + top;
            res = 31 * res + right;
            res = 31 * res + bottom;
            return res;
        }
    }

    /** GameStream has no receiver DPI field: derive a desktop density from its
     * negotiated pixel dimensions, independent of the local handset configuration.
     * A 1080p landscape desktop has a 1080dp short edge before user UI scaling. */
    public static int computeGameStreamDesktopDpi(int width, int height) {
        int shortEdge = Math.max(240, Math.min(width, height));
        int target = Math.round(shortEdge * 160f / 1080f);
        return Math.max(MIN_DPI, Math.min(320, target));
    }

    public static int dpToPx(float dp, int dpi) {
        if (dp <= 0f) return 0;
        int effDpi = clampDpi(dpi);
        return Math.max(1, Math.round(dp * (effDpi / 160.0f)));
    }

    public static int alignEven(int value, int minVal, int maxVal) {
        int clamped = Math.max(minVal, Math.min(maxVal, value));
        return (clamped & ~1);
    }

    public static int clampDpi(int dpi) {
        if (dpi <= 0) return 220;
        return Math.max(MIN_DPI, Math.min(MAX_DPI, dpi));
    }

    public static final int MAX_SUPERSAMPLED_LONG_EDGE = 2400;
    public static final long MAX_SUPERSAMPLED_PIXELS = 3_800_000L;
    public static final int MAX_STANDALONE_LONG_EDGE = 2160;
    public static final long MAX_STANDALONE_PIXELS = 2_800_000L;

    public static int computeAutoDpi(int w, int h) {
        int minEdge = Math.min(Math.max(1, w), Math.max(1, h));
        float targetDp = (minEdge <= 960) ? 412f : 720f;
        return Math.max(160, Math.min(440, Math.round(minEdge * 160f / targetDp)));
    }

    public static int clampDpi(int dpi, int fallbackW, int fallbackH) {
        if (dpi < 80 || dpi > 640) {
            return computeAutoDpi(fallbackW, fallbackH);
        }
        return dpi;
    }

    /**
     * Computes a crisp, readable DPI for a remote standalone floating app VirtualDisplay
     * ({@code streamW x streamH}) when the receiver did not specify an explicit DPI.
     */
    public static int computeStandaloneAppDpi(
            int streamW,
            int streamH,
            int hostDisplayW,
            int hostDisplayH,
            int hostDisplayDpi,
            int dpiScalePct) {
        int safeStreamW = Math.max(240, streamW);
        int safeStreamH = Math.max(240, streamH);
        int streamShort = Math.min(safeStreamW, safeStreamH);
        boolean isPortrait = safeStreamH >= safeStreamW;

        float hostShortDp = 400f;
        if (hostDisplayW > 0 && hostDisplayH > 0 && hostDisplayDpi >= 120 && hostDisplayDpi <= 800) {
            int hostShortPx = Math.min(hostDisplayW, hostDisplayH);
            hostShortDp = Math.max(360f, Math.min(960f, hostShortPx * 160f / hostDisplayDpi));
        }

        float targetShortDp;
        if (isPortrait) {
            if (hostShortDp <= 520f) {
                // Phone host: keep readable ~385-412dp logical width so text is never tiny inside floating windows
                targetShortDp = Math.max(360f, Math.min(412f, hostShortDp));
            } else {
                float aspect = (float) safeStreamW / (float) safeStreamH;
                targetShortDp = (aspect < 0.72f)
                        ? Math.max(380f, Math.min(440f, hostShortDp * 0.58f))
                        : Math.max(460f, Math.min(600f, hostShortDp * 0.78f));
            }
        } else {
            targetShortDp = Math.max(360f, Math.min(540f, hostShortDp));
        }

        int baseDpi = Math.round(streamShort * 160f / targetShortDp);
        int clampedPct = io.github.lengsukq.opaldesk.input.DisplayTuningBounds.clampDpiScalePercent(dpiScalePct);
        int scaled = Math.round(baseDpi * (clampedPct / 100f));
        return Math.max(MIN_DPI, Math.min(MAX_DPI, scaled));
    }

    /**
     * Resolves encoder-aligned {@code [streamW, streamH, streamDpi]} for a standalone floating app
     * session. Respects receiver-computed 1:1 readable DPI and proportionally supersamples up toward
     * {@code hostDisplayDpi} so density-pinned apps (e.g. WeChat {@code always-compat} on 560dpi phones)
     * render at the exact same logical layout & crispness as standard Android apps.
     */
    public static int[] resolveStandaloneStreamSpec(
            int reqW,
            int reqH,
            int reqDpi,
            int hostDisplayW,
            int hostDisplayH,
            int hostDisplayDpi,
            int dpiScalePct) {
        int[] aligned = alignForEncoder(reqW, reqH, 8);
        int baseW = aligned[0];
        int baseH = aligned[1];
        int clampedPct = io.github.lengsukq.opaldesk.input.DisplayTuningBounds.clampDpiScalePercent(dpiScalePct);
        int baseDpi;
        if (reqDpi >= 120 && reqDpi <= MAX_DPI) {
            baseDpi = Math.max(MIN_DPI, Math.min(MAX_DPI, Math.round(reqDpi * (clampedPct / 100f))));
        } else {
            baseDpi = computeStandaloneAppDpi(baseW, baseH, hostDisplayW, hostDisplayH, hostDisplayDpi, clampedPct);
        }

        int targetHostDpi = (hostDisplayDpi >= 240 && hostDisplayDpi <= MAX_DPI) ? hostDisplayDpi : 0;
        if (targetHostDpi > baseDpi) {
            float scale = computeSupersampleScale(
                    baseW, baseH, baseDpi, targetHostDpi, MAX_STANDALONE_LONG_EDGE, MAX_STANDALONE_PIXELS);
            if (scale > 1.05f) {
                int[] up = alignForEncoder(
                        Math.round(baseW * scale),
                        Math.round(baseH * scale),
                        8);
                // Compute effective actual ratio so logical dp (width / (dpi/160)) stays exact
                float actualScale = (float) up[0] / (float) baseW;
                int upDpi = Math.max(MIN_DPI, Math.min(MAX_DPI, Math.round(baseDpi * actualScale)));
                return new int[]{up[0], up[1], upDpi};
            }
        }
        return new int[]{baseW, baseH, baseDpi};
    }

    public static final int WINDOW_SUPERSAMPLE_COMPAT = 0;
    public static final int WINDOW_SUPERSAMPLE_BALANCED = 1;
    public static final int WINDOW_SUPERSAMPLE_NATIVE_1X = 2;

    private static final int BALANCED_SUPERSAMPLED_LONG_EDGE = 1920;
    private static final long BALANCED_SUPERSAMPLED_PIXELS = 2_200_000L;
    private static final float BALANCED_SUPERSAMPLE_MAX_SCALE = 1.45f;

    public static int clampWindowSupersampleMode(int mode) {
        if (mode == WINDOW_SUPERSAMPLE_BALANCED || mode == WINDOW_SUPERSAMPLE_NATIVE_1X) {
            return mode;
        }
        return WINDOW_SUPERSAMPLE_COMPAT;
    }

    public static int[] resolveWindowBufferSpec(
            IntRect windowFrame,
            int canvasDpi,
            boolean fullscreen,
            WindowProfile profile,
            int dpiScalePct,
            int hostDisplayDpi) {
        return resolveWindowBufferSpec(
                windowFrame, canvasDpi, fullscreen, profile, dpiScalePct, hostDisplayDpi, 0, WINDOW_SUPERSAMPLE_COMPAT);
    }

    /**
     * Resolves {@code [bufW, bufH, vdDpi]} for a compositor window's isolated VirtualDisplay.
     * When {@code customDpiOverride} is in {@code [MIN_DPI, MAX_DPI]}, applies that exact DPI directly
     * without supersampling distortion. Otherwise scales buffer pixels and VirtualDisplay DPI together
     * toward {@code hostDisplayDpi} (keeping exact logical dp invariant!) so apps that pin Display 0
     * compat density (e.g. WeChat {@code compat={440/560dpi}}) never explode or clip when shrunk.
     */
    public static int[] resolveWindowBufferSpec(
            IntRect windowFrame,
            int canvasDpi,
            boolean fullscreen,
            WindowProfile profile,
            int dpiScalePct,
            int hostDisplayDpi,
            int customDpiOverride) {
        return resolveWindowBufferSpec(
                windowFrame, canvasDpi, fullscreen, profile, dpiScalePct, hostDisplayDpi,
                customDpiOverride, WINDOW_SUPERSAMPLE_COMPAT);
    }

    /** Minimum short-edge buffer px for TABLET profile so even MIN_DPI (120) guarantees >= 600dp. */
    public static final int TABLET_MIN_SHORT_EDGE_PX = 480;

    public static int[] resolveWindowBufferSpec(
            IntRect windowFrame,
            int canvasDpi,
            boolean fullscreen,
            WindowProfile profile,
            int dpiScalePct,
            int hostDisplayDpi,
            int customDpiOverride,
            int supersampleMode) {
        return resolveWindowBufferSpec(windowFrame, canvasDpi, fullscreen, profile, dpiScalePct,
                hostDisplayDpi, customDpiOverride, supersampleMode, canvasDpi);
    }

    /**
     * Use one density baseline for the entire workspace. A physically tablet-sized
     * landscape display needs headroom for desktop chrome and moderate UI enlargement:
     * 800dp at the default scale leaves 640dp at 125%. Small displays inherit native
     * density and user absolute overrides retain their exact meaning.
     */
    public static int resolveResponsiveWorkspaceDpi(int canvasW, int canvasH, int canvasDpi,
            IntRect maximizedFrame) {
        int nativeDpi = clampDpi(canvasDpi);
        if (maximizedFrame == null || canvasW <= canvasH
                || Math.min(canvasW, canvasH) * 160L < 600L * nativeDpi) return nativeDpi;
        int[] content = computeContentBufferSize(maximizedFrame, nativeDpi, false);
        int shortPx = Math.min(content[0], content[1]);
        // An unusually constrained workspace should not make every application tiny.
        if (shortPx * 160L < 480L * nativeDpi) return nativeDpi;
        return Math.min(nativeDpi, clampDpi((int) (shortPx * 160L / 800L)));
    }

    public static int[] resolveWindowBufferSpec(
            IntRect windowFrame,
            int canvasDpi,
            boolean fullscreen,
            WindowProfile profile,
            int dpiScalePct,
            int hostDisplayDpi,
            int customDpiOverride,
            int supersampleMode,
            int responsiveWorkspaceDpi) {
        int[] raw = computeContentBufferSize(windowFrame, canvasDpi, fullscreen);
        int rawW = raw[0];
        int rawH = raw[1];
        WindowProfile effProfile = (profile != null) ? profile : WindowProfile.RESPONSIVE;
        if (customDpiOverride >= MIN_DPI && customDpiOverride <= MAX_DPI) {
            return new int[]{rawW, rawH, clampDpi(customDpiOverride)};
        }
        // For TABLET dual-pane / Activity Embedding, ensure buffer short edge is tall enough (>= 480px)
        // that even MIN_DPI (120) yields >= 600dp smallestScreenWidthDp while keeping exact aspect ratio.
        if (effProfile == WindowProfile.TABLET) {
            int rawShort = Math.min(rawW, rawH);
            if (rawShort > 0 && rawShort < TABLET_MIN_SHORT_EDGE_PX) {
                float upRatio = (float) TABLET_MIN_SHORT_EDGE_PX / (float) rawShort;
                rawW = alignEven(Math.round(rawW * upRatio), 240, MAX_WINDOW_EDGE_PX);
                rawH = alignEven(Math.round(rawH * upRatio), 200, MAX_WINDOW_EDGE_PX);
            }
        }
        int baseDpi = effProfile == WindowProfile.RESPONSIVE
                ? io.github.lengsukq.opaldesk.input.DisplayTuningBounds.resolveResponsiveDpi(responsiveWorkspaceDpi, dpiScalePct)
                : effProfile.resolveContentDpi(rawW, rawH, dpiScalePct);
        int mode = clampWindowSupersampleMode(supersampleMode);
        if (mode == WINDOW_SUPERSAMPLE_NATIVE_1X) {
            return new int[]{rawW, rawH, baseDpi};
        }
        int targetHostDpi = (hostDisplayDpi >= 240 && hostDisplayDpi <= MAX_DPI) ? hostDisplayDpi : 0;
        if (targetHostDpi > baseDpi) {
            int maxLong = (mode == WINDOW_SUPERSAMPLE_BALANCED)
                    ? BALANCED_SUPERSAMPLED_LONG_EDGE : MAX_SUPERSAMPLED_LONG_EDGE;
            long maxPixels = (mode == WINDOW_SUPERSAMPLE_BALANCED)
                    ? BALANCED_SUPERSAMPLED_PIXELS : MAX_SUPERSAMPLED_PIXELS;
            float scale = computeSupersampleScale(rawW, rawH, baseDpi, targetHostDpi, maxLong, maxPixels);
            if (mode == WINDOW_SUPERSAMPLE_BALANCED) {
                scale = Math.min(scale, BALANCED_SUPERSAMPLE_MAX_SCALE);
            }
            if (scale > 1.05f) {
                int upW = alignEven(Math.round(rawW * scale), 240, MAX_WINDOW_EDGE_PX);
                int upH = alignEven(Math.round(rawH * scale), 200, MAX_WINDOW_EDGE_PX);
                float actualScale = (float) upW / (float) rawW;
                int upDpi = Math.max(MIN_DPI, Math.min(MAX_DPI, Math.round(baseDpi * actualScale)));
                if (effProfile == WindowProfile.TABLET) {
                    int maxSw600Dpi = WindowProfile.maxDpiForSmallestWidthDp(
                            upW, upH, WindowProfile.TABLET_MIN_SMALLEST_WIDTH_DP);
                    upDpi = Math.max(MIN_DPI, Math.min(upDpi, maxSw600Dpi));
                }
                return new int[]{upW, upH, upDpi};
            }
        }
        return new int[]{rawW, rawH, baseDpi};
    }

    /**
     * Stabilizes VirtualDisplay {@code densityDpi} during live window resize / maximize / fullscreen
     * transitions so apps that cache {@code DisplayMetrics} (e.g. video player quality drawers) do not
     * suffer sudden 2x DPI jumps or spurious density reconfigurations on minor border drags.
     */
    public static int[] stabilizeResizeBufferSpec(int[] nextSpec, int prevDpi, int customDpiOverride) {
        return stabilizeResizeBufferSpec(nextSpec, prevDpi, customDpiOverride, null);
    }

    public static int[] stabilizeResizeBufferSpec(
            int[] nextSpec, int prevDpi, int customDpiOverride, WindowProfile profile) {
        if (nextSpec == null || nextSpec.length < 3) return nextSpec;
        // Responsive buffers already pair render scale and density. Reusing an old
        // supersampled density with a newly sized buffer would change logical dp.
        if (profile == WindowProfile.RESPONSIVE) return nextSpec;
        if (customDpiOverride >= MIN_DPI && customDpiOverride <= MAX_DPI) return nextSpec;
        if (prevDpi < MIN_DPI || prevDpi > MAX_DPI) return nextSpec;
        int nextW = nextSpec[0];
        int nextH = nextSpec[1];
        int nextDpi = nextSpec[2];
        int maxTabletDpi = (profile == WindowProfile.TABLET)
                ? WindowProfile.maxDpiForSmallestWidthDp(nextW, nextH, WindowProfile.TABLET_MIN_SMALLEST_WIDTH_DP)
                : MAX_DPI;
        if (nextDpi == prevDpi) {
            return (profile == WindowProfile.TABLET && prevDpi > maxTabletDpi)
                    ? new int[]{nextW, nextH, Math.max(MIN_DPI, maxTabletDpi)}
                    : nextSpec;
        }

        int deadband = Math.max(16, Math.round(prevDpi * 0.12f));
        if (Math.abs(nextDpi - prevDpi) <= deadband) {
            int chosen = (profile == WindowProfile.TABLET) ? Math.max(MIN_DPI, Math.min(prevDpi, maxTabletDpi)) : prevDpi;
            return new int[]{nextW, nextH, chosen};
        }
        int minEdge = Math.min(nextW, nextH);
        int logicalMinDpAtPrev = (prevDpi > 0) ? Math.round((minEdge * 160f) / prevDpi) : 0;
        int minHealthyDp = (profile == WindowProfile.TABLET) ? WindowProfile.TABLET_MIN_SMALLEST_WIDTH_DP : 320;
        if (prevDpi >= 180 && prevDpi <= 420 && logicalMinDpAtPrev >= minHealthyDp && logicalMinDpAtPrev <= 1080) {
            int chosen = (profile == WindowProfile.TABLET) ? Math.max(MIN_DPI, Math.min(prevDpi, maxTabletDpi)) : prevDpi;
            return new int[]{nextW, nextH, chosen};
        }
        int minAllowed = Math.max(MIN_DPI, Math.round(prevDpi * 0.80f));
        int maxAllowed = Math.min(MAX_DPI, Math.round(prevDpi * 1.20f));
        int stabilized = Math.max(minAllowed, Math.min(maxAllowed, nextDpi));
        if (profile == WindowProfile.TABLET) {
            stabilized = Math.max(MIN_DPI, Math.min(stabilized, maxTabletDpi));
        }
        return new int[]{nextW, nextH, stabilized};
    }

    /**
     * Caps a VirtualDisplay buffer at {@code budgetPx} total pixels using ONE coefficient on both
     * axes, and scales {@code dpi} by that same coefficient so logical dp stays invariant.
     *
     * <p>Why one coefficient: pixels above the host panel's real resolution can never be shown, so
     * they only burn SurfaceFlinger composition and memory. Clamping each axis on its own would
     * change the aspect ratio and add black bars; clamping both by {@code sqrt(budget/px)} keeps the
     * ratio (and therefore the host-side scaling) untouched. Fullscreen slots already equal the host
     * panel, so the budget is a no-op there and 1:1 output is preserved without a fullscreen branch.
     */
    public static int[] clampToPixelBudget(int w, int h, int dpi, long budgetPx) {
        return clampToPixelBudget(w, h, dpi, budgetPx, false);
    }

    /**
     * @param keepDpi keep {@code dpi} untouched when the budget shrinks the buffer. A user-specified
     *                per-app density must stay constant while the window resizes or goes fullscreen
     *                (issue #7), so there the cap only moves the pixels and the logical dp follow;
     *                profile-derived densities keep scaling together with the pixels as before.
     */
    public static int[] clampToPixelBudget(int w, int h, int dpi, long budgetPx, boolean keepDpi) {
        if (w <= 0 || h <= 0) return new int[]{w, h, dpi};
        if (budgetPx <= 0L) return new int[]{w, h, dpi};
        long pixels = (long) w * (long) h;
        if (pixels <= budgetPx) return new int[]{w, h, dpi};
        double scale = Math.sqrt((double) budgetPx / (double) pixels);
        int cappedW = alignEven((int) Math.floor(w * scale), 240, MAX_WINDOW_EDGE_PX);
        int cappedH = alignEven((int) Math.floor(h * scale), 200, MAX_WINDOW_EDGE_PX);
        if (cappedW <= 0 || cappedH <= 0) return new int[]{w, h, dpi};
        int cappedDpi = keepDpi
                ? clampDpi(dpi)
                : clampDpi((int) Math.round(dpi * ((double) cappedW / (double) w)));
        return new int[]{cappedW, cappedH, cappedDpi};
    }

    /** Shortest allowed edge of a user-pinned per-app resolution, measured in dp at that spec's density. */
    public static final int MIN_APP_OVERRIDE_EDGE_DP = 220;

    /**
     * Clamps a user-pinned per-app VirtualDisplay spec ({@code 宽 × 高} typed by the user) in the
     * documented order: short edge at least {@link #MIN_APP_OVERRIDE_EDGE_DP}dp at this spec's own
     * density, then {@link #MAX_WINDOW_EDGE_PX} per edge, then even alignment, then the presentation
     * pixel budget. The density is deliberately NOT rescaled with the pixels: an explicit per-app DPI
     * is a separate user decision that has to survive the clamp (see the class contract of
     * {@link #clampToPixelBudget(int, int, int, long, boolean)}).
     *
     * @return {@code [width, height, dpi]}; {@code {0, 0, dpi}} when no pixel size was requested.
     */
    public static int[] clampAppOverrideSpec(int requestedWidth, int requestedHeight, int dpi, long budgetPx) {
        int effDpi = clampDpi(dpi);
        if (requestedWidth <= 0 || requestedHeight <= 0) return new int[]{0, 0, effDpi};
        int w = requestedWidth;
        int h = requestedHeight;
        int minEdgePx = dpToPx(MIN_APP_OVERRIDE_EDGE_DP, effDpi);
        int shortEdge = Math.min(w, h);
        if (shortEdge < minEdgePx) {
            float up = (float) minEdgePx / (float) shortEdge;
            w = Math.round(w * up);
            h = Math.round(h * up);
        }
        w = alignEven(Math.min(w, MAX_WINDOW_EDGE_PX), 2, MAX_WINDOW_EDGE_PX);
        h = alignEven(Math.min(h, MAX_WINDOW_EDGE_PX), 2, MAX_WINDOW_EDGE_PX);
        return clampToPixelBudget(w, h, effDpi, budgetPx, true);
    }

    private static float computeSupersampleScale(
            int w, int h, int baseDpi, int targetHostDpi, int maxLongEdge, long maxPixels) {
        if (w <= 0 || h <= 0 || baseDpi <= 0 || targetHostDpi <= baseDpi) return 1.0f;
        int longEdge = Math.max(w, h);
        if (longEdge >= maxLongEdge) return 1.0f;
        double pixels = (double) w * (double) h;
        if (pixels >= (double) maxPixels) return 1.0f;
        float dpiScale = (float) targetHostDpi / (float) baseDpi;
        float longCap = (float) maxLongEdge / (float) longEdge;
        float pixelCap = (float) Math.sqrt((double) maxPixels / pixels);
        return Math.max(1.0f, Math.min(dpiScale, Math.min(longCap, pixelCap)));
    }

    public static int normalizeRotation(int rot) {
        return io.github.lengsukq.opaldesk.input.DisplayGeometryCore.normalizeQuarterTurns(rot);
    }

    public static final int DISPLAY_MODE_DEX = 0;
    public static final int DISPLAY_MODE_MIRROR = 1;
    public static final int DISPLAY_MODE_UNCHANGED = 0xFF;
    public static final int MIN_MIRROR_LONG_EDGE = 1280;
    public static final int MAX_MIRROR_LONG_EDGE = 2400;

    /**
     * Resolves the target OpalCast display mode for {@code SYS_TOGGLE_DISPLAY_MODE}.
     * Explicit {@code 0} ({@link #DISPLAY_MODE_DEX}) and {@code 1} ({@link #DISPLAY_MODE_MIRROR})
     * select that mode idempotently; negative values or {@code 0xFF} toggle the current mode.
     */
    public static int resolveTargetDisplayMode(int currentMode, int actionArg) {
        if (actionArg == DISPLAY_MODE_DEX) return DISPLAY_MODE_DEX;
        if (actionArg == DISPLAY_MODE_MIRROR) return DISPLAY_MODE_MIRROR;
        return (currentMode == DISPLAY_MODE_MIRROR) ? DISPLAY_MODE_DEX : DISPLAY_MODE_MIRROR;
    }

    /**
     * Computes encoder-aligned {@code [mirrorW, mirrorH, mirrorDpi]} matching Display 0's live
     * orientation and aspect ratio while scaling the long edge to fit inside {@code maxLongEdge}
     * (clamped to {@code [1280, 2400]}) so hardware encoders sustain smooth high-FPS mirroring
     * without letterboxing or distortion.
     */
    public static int[] computeMirrorStreamSpec(
            int primaryW,
            int primaryH,
            int primaryDpi,
            int maxLongEdge,
            int alignment) {
        int srcW = primaryW > 0 ? primaryW : 1080;
        int srcH = primaryH > 0 ? primaryH : 1920;
        int srcDpi = clampDpi(primaryDpi, srcW, srcH);
        int align = Math.max(2, alignment);
        if ((align & 1) != 0) align += 1;

        int capLong = (maxLongEdge > 0)
                ? Math.max(MIN_MIRROR_LONG_EDGE, Math.min(MAX_MIRROR_LONG_EDGE, maxLongEdge))
                : MAX_MIRROR_LONG_EDGE;
        int srcLong = Math.max(srcW, srcH);
        double scale = (srcLong > capLong) ? ((double) capLong / (double) srcLong) : 1.0;

        int rawW = (int) Math.round(srcW * scale);
        int rawH = (int) Math.round(srcH * scale);
        int[] aligned = alignForEncoder(rawW, rawH, align, align);
        double actualScale = (double) Math.max(aligned[0], aligned[1]) / (double) Math.max(1, srcLong);
        int mirrorDpi = clampDpi((int) Math.round(srcDpi * actualScale), aligned[0], aligned[1]);
        return new int[]{aligned[0], aligned[1], mirrorDpi};
    }

    /**
     * Maps a remote pointer coordinate {@code (x, y)} from encoded stream space
     * {@code [0, streamW) x [0, streamH)} into the target display's logical coordinate space
     * {@code [0, targetW) x [0, targetH)}.
     */
    public static float[] mapRemotePointToTargetDisplay(
            float x,
            float y,
            int streamW,
            int streamH,
            int targetW,
            int targetH) {
        int sw = Math.max(2, streamW);
        int sh = Math.max(2, streamH);
        int tw = Math.max(2, targetW);
        int th = Math.max(2, targetH);
        return new float[]{
                io.github.lengsukq.opaldesk.input.RectInputMatrix.mapAxis(x, sw, tw),
                io.github.lengsukq.opaldesk.input.RectInputMatrix.mapAxis(y, sh, th)
        };
    }

    public static final int MIN_SESSION_BITRATE_KBPS = 2_500;
    public static final int WIRELESS_MAX_BITRATE_KBPS = 80_000;
    public static final int WIRED_MAX_BITRATE_KBPS = 100_000;
    public static final int AUTO_RECOMMENDED_MAX_BITRATE_KBPS = 60_000;
    public static final int HEVC_BITRATE_SCALE_PCT = 85;
    public static final int MIN_STATUS_BAR_INSET_SDK = 34;

    public static final long AGGRESSIVE_REPEAT_FRAME_AFTER_US = 100_000L;
    public static final long DEFAULT_REPEAT_FRAME_AFTER_US = 1_000_000L;
    public static final int AVC_PROFILE_MAIN = 2, AVC_PROFILE_HIGH = 8;
    public static final int AVC_LEVEL_42 = 0x2000, AVC_LEVEL_51 = 0x8000, AVC_LEVEL_52 = 0x10000;
    public static final int HEVC_PROFILE_MAIN = 1;
    public static final int HEVC_MAIN_TIER_LEVEL_41 = 0x1000, HEVC_MAIN_TIER_LEVEL_5 = 0x4000, HEVC_MAIN_TIER_LEVEL_51 = 0x10000;
    private static final int HEVC_MAIN_TIER_MASK = 0x05555555; // AOSP HEVCMainTierLevel* even bit positions

    private static final int SINK_TYPE_REMOTE_USB = 2;
    private static final int SINK_TYPE_REMOTE_USB_TETHER = 6;

    public enum ReconfigureAction {
        NO_OP,
        BITRATE_ONLY,
        DPI_ONLY,
        FULL_RECONFIGURE
    }

    public static boolean isWiredSinkType(int sinkType) {
        return sinkType == SINK_TYPE_REMOTE_USB || sinkType == SINK_TYPE_REMOTE_USB_TETHER;
    }

    public static int resolveMaxBitrateKbpsForSink(int sinkType) {
        return isWiredSinkType(sinkType) ? WIRED_MAX_BITRATE_KBPS : WIRELESS_MAX_BITRATE_KBPS;
    }

    /**
     * Classifies a live RESIZE_CONFIG transition so bitrate-only and DPI-only updates avoid tearing
     * down and recreating the hardware MediaCodec encoder (zero black flash, zero IDR storm).
     */
    public static ReconfigureAction planReconfigureAction(
            int curW, int curH, int curDpi, float curFps, int curBitrateKbps, int curMode, int curRot,
            int nextW, int nextH, int nextDpi, float nextFps, int nextBitrateKbps, int nextMode, int nextRot) {
        boolean encoderShapeUnchanged = (curW == nextW)
                && (curH == nextH)
                && (Math.abs(curFps - nextFps) < 0.5f)
                && (curMode == nextMode)
                && (curRot == nextRot);
        if (!encoderShapeUnchanged) {
            return ReconfigureAction.FULL_RECONFIGURE;
        }
        if (curDpi != nextDpi) {
            return ReconfigureAction.DPI_ONLY;
        }
        if (curBitrateKbps != nextBitrateKbps) {
            return ReconfigureAction.BITRATE_ONLY;
        }
        return ReconfigureAction.NO_OP;
    }

    /**
     * Chooses static-screen repeat-frame cadence based on receiver platform & target FPS:
     * Android high-refresh peers (>60Hz) use 10Hz keepalive to prevent receiver panels (e.g.
     * HyperOS MiMediaCodec) from throttling down to 30Hz; Mac/Windows/Web and 60Hz streams use
     * 1Hz to slash static VENC & Wi-Fi radio wakeups (and heat) by 10x.
     */
    public static long resolveRepeatPreviousFrameAfterUs(String clientPlatform, float targetFps) {
        boolean isAndroidPeer = "android".equalsIgnoreCase(
                clientPlatform != null ? clientPlatform.trim() : "");
        return (isAndroidPeer && targetFps > 60.5f)
                ? AGGRESSIVE_REPEAT_FRAME_AFTER_US
                : DEFAULT_REPEAT_FRAME_AFTER_US;
    }

    /**
     * Qualcomm C2/OMX hardware encoders require CBR to disable CVPFilter/evaDme 4-frame lookahead;
     * known non-Qualcomm HW encoders (MediaTek/Exynos/HiSilicon/Unisoc) benefit from VBR for lower
     * static power and cleaner high-motion text bursts.
     */
    public static boolean shouldPreferCbrMode(String codecName) {
        if (codecName == null || codecName.trim().isEmpty()) {
            return true;
        }
        String lower = codecName.trim().toLowerCase(java.util.Locale.US);
        if (lower.startsWith("c2.mtk.") || lower.startsWith("omx.mtk.")
                || lower.startsWith("c2.exynos.") || lower.startsWith("omx.exynos.")
                || lower.startsWith("c2.hisi.") || lower.startsWith("omx.hisi.")
                || lower.startsWith("c2.unisoc.") || lower.startsWith("omx.sprd.")) {
            return false;
        }
        return true;
    }

    /**
     * Selects H.264 High/Main (capped at Level 5.2) or HEVC Main **Main-Tier only** (capped at Level 5.1)
     * so hardware encoders never stamp HEVC High Tier or Level 6.x that Windows D3D11/DXVA decoders reject.
     */
    public static int[] selectPreferredProfileLevel(String mime, int[] profiles, int[] levels) {
        if (mime == null || profiles == null || levels == null || profiles.length == 0) {
            return new int[]{0, 0};
        }
        int count = Math.min(profiles.length, levels.length);
        if ("video/avc".equalsIgnoreCase(mime)) {
            int high = findCompatibleLevel(profiles, levels, count, AVC_PROFILE_HIGH, 0, AVC_LEVEL_52);
            if (high > 0) return new int[]{AVC_PROFILE_HIGH, high};
            int main = findCompatibleLevel(profiles, levels, count, AVC_PROFILE_MAIN, 0, AVC_LEVEL_52);
            if (main > 0) return new int[]{AVC_PROFILE_MAIN, main};
        } else if ("video/hevc".equalsIgnoreCase(mime)) {
            int main = findCompatibleLevel(
                    profiles, levels, count, HEVC_PROFILE_MAIN, HEVC_MAIN_TIER_MASK, HEVC_MAIN_TIER_LEVEL_51);
            if (main > 0) return new int[]{HEVC_PROFILE_MAIN, main};
        }
        return new int[]{0, 0};
    }

    private static int findCompatibleLevel(
            int[] profiles, int[] levels, int count, int targetProfile, int allowedMask, int maxCap) {
        int bestWithinCap = 0;
        int smallestAboveCap = 0;
        for (int i = 0; i < count; i++) {
            int lvl = levels[i];
            if (profiles[i] != targetProfile || lvl <= 0) continue;
            if (allowedMask != 0 && ((lvl & allowedMask) != lvl || (lvl & (lvl - 1)) != 0)) continue;
            if (lvl <= maxCap) {
                if (lvl > bestWithinCap) bestWithinCap = lvl;
            } else if (smallestAboveCap == 0 || lvl < smallestAboveCap) {
                smallestAboveCap = lvl;
            }
        }
        return bestWithinCap > 0 ? bestWithinCap : smallestAboveCap;
    }

    /**
     * Picks the lowest standard conformant level (never exceeding {@code maxSupportedLevel}) that
     * accommodates {@code width x height @ fps} so 1080p/2K streams never force Level 5.2+ or High Tier.
     */
    public static int resolveEncoderLevelForStream(
            String mime, int maxSupportedLevel, int width, int height, float fps) {
        if (maxSupportedLevel <= 0) return 0;
        long pixels = (long) Math.max(1, width) * Math.max(1, height);
        float safeFps = (Float.isFinite(fps) && fps > 0f) ? fps : 60f;
        double sampleRate = (double) pixels * (double) safeFps;
        int desired;
        if ("video/hevc".equalsIgnoreCase(mime)) {
            if (pixels <= 2_228_224L && sampleRate <= 135_000_000.0) {
                desired = HEVC_MAIN_TIER_LEVEL_41;
            } else if (pixels <= 4_194_304L && sampleRate <= 270_000_000.0) {
                desired = HEVC_MAIN_TIER_LEVEL_5;
            } else {
                desired = HEVC_MAIN_TIER_LEVEL_51;
            }
        } else if ("video/avc".equalsIgnoreCase(mime)) {
            if (pixels <= 2_228_224L && sampleRate <= 135_000_000.0) {
                desired = AVC_LEVEL_42;
            } else if (pixels <= 4_194_304L && sampleRate <= 270_000_000.0) {
                desired = AVC_LEVEL_51;
            } else {
                desired = AVC_LEVEL_52;
            }
        } else {
            return maxSupportedLevel;
        }
        return Math.min(maxSupportedLevel, desired);
    }

    /**
     * Only attach shell-owned {@code TYPE_STATUS_BAR} inset windows on Android 14+ (API 34+),
     * avoiding asynchronous main-Looper {@code ViewRootImpl} crashes on Android 11-13 ROMs.
     */
    public static boolean isVirtualDisplayStatusBarInsetSupported(int sdkInt) {
        return sdkInt >= MIN_STATUS_BAR_INSET_SDK;
    }

    /**
     * Permanently disables per-display status-bar inset attachment when WindowManager rejects the
     * shell PID (e.g., {@code IllegalStateException("Unknown pid")} or
     * {@code SecurityException("Failed to find PID")} on restrictive OEM builds).
     */
    public static boolean shouldDisableStatusBarInsetOnError(Throwable t) {
        if (t == null) return false;
        String msg = t.getMessage();
        if (msg == null) return false;
        return (t instanceof IllegalStateException && (msg.contains("Unknown pid")
                || msg.contains("ApplicationSharedMemory not initialized")))
                || (t instanceof SecurityException && msg.contains("Failed to find PID"));
    }

    public static int clampBitrateKbps(int bitrateKbps, int minKbps, int maxKbps) {
        int lo = Math.max(500, minKbps);
        int hi = Math.max(lo, maxKbps);
        if (bitrateKbps <= 0) return Math.min(hi, Math.max(lo, 12_000));
        return Math.max(lo, Math.min(hi, bitrateKbps));
    }

    /**
     * Resolves the effective OpalCast session bitrate: honors any explicit positive client bitrate
     * request (so power-saving or standalone-window caps are never overridden upward) and falls back
     * to codec-aware recommendations only when the client passes {@code <= 0} (auto).
     */
    public static int resolveSessionBitrateKbps(
            int requestedBitrateKbps,
            int w,
            int h,
            float fps,
            boolean preferHevc,
            int maxBitrateKbps) {
        int raw = (requestedBitrateKbps > 0)
                ? requestedBitrateKbps
                : computeRecommendedBitrateKbps(w, h, fps, preferHevc, maxBitrateKbps);
        return clampBitrateKbps(raw, MIN_SESSION_BITRATE_KBPS, maxBitrateKbps);
    }

    public static int computeRecommendedBitrateKbps(
            int w,
            int h,
            float fps,
            boolean preferHevc,
            int maxBitrateKbps) {
        long pixels = (long) Math.max(640, w) * Math.max(480, h);
        boolean uhd = pixels >= 5_500_000L; // >= 4K / super-ultrawide
        boolean highRes = pixels >= 2_800_000L; // >= 2560x1100
        boolean highFps = fps >= 85f;
        int baseKbps;
        int autoCeiling = Math.min(maxBitrateKbps, AUTO_RECOMMENDED_MAX_BITRATE_KBPS);
        if (uhd && highFps) baseKbps = autoCeiling;
        else if (uhd) baseKbps = 24_000;
        else if (highRes && highFps) baseKbps = 22_000;
        else if (highRes) baseKbps = 16_000;
        else if (highFps) baseKbps = 15_000;
        else baseKbps = 11_000;
        if (preferHevc) {
            return Math.max(MIN_SESSION_BITRATE_KBPS, (baseKbps * HEVC_BITRATE_SCALE_PCT) / 100);
        }
        return baseKbps;
    }

    /**
     * Scales {@code (reqW, reqH)} proportionally to fit inside an encoder's maximum supported
     * {@code (maxW, maxH)} bounds while preserving aspect ratio and aligning down to
     * {@code (alignW, alignH)} so neither edge exceeds the hardware limit.
     */
    public static int[] fitDimensionsToMaxBounds(
            int reqW,
            int reqH,
            int maxW,
            int maxH,
            int alignW,
            int alignH) {
        int aw = Math.max(2, alignW);
        int ah = Math.max(2, alignH);
        int[] base = alignForEncoder(reqW, reqH, aw, ah);
        int w = base[0];
        int h = base[1];
        if (maxW <= 0 || maxH <= 0 || (w <= maxW && h <= maxH)) {
            return new int[]{w, h};
        }
        double scale = Math.min((double) maxW / (double) w, (double) maxH / (double) h);
        int capW = (maxW / aw) * aw;
        int capH = (maxH / ah) * ah;
        int scaledW = ((int) Math.floor(w * scale) / aw) * aw;
        int scaledH = ((int) Math.floor(h * scale) / ah) * ah;
        int minW = Math.min(capW, Math.max(aw, (320 / aw) * aw));
        int minH = Math.min(capH, Math.max(ah, (320 / ah) * ah));
        scaledW = Math.max(minW, Math.min(capW, scaledW));
        scaledH = Math.max(minH, Math.min(capH, scaledH));
        return new int[]{Math.max(aw, scaledW), Math.max(ah, scaledH)};
    }

    /**
     * Builds a deduplicated descending list of FPS candidates starting from
     * {@code min(requestedFps, maxSupportedFps)} with safe {@code 60f} / {@code 30f} fallbacks for
     * encoders whose hardware rate ceiling rejects high-refresh requests (e.g. 120fps on mid-tier SoCs).
     */
    public static float[] buildEncoderFpsCandidates(float requestedFps, float maxSupportedFps) {
        float req = clampFps(requestedFps, 60f);
        float primary = (Float.isFinite(maxSupportedFps) && maxSupportedFps >= 15f)
                ? Math.max(15f, Math.min(req, maxSupportedFps))
                : req;
        float[] buf = new float[3];
        int count = 0;
        buf[count++] = primary;
        if (primary > 60.5f) {
            buf[count++] = 60f;
        }
        if (primary > 30.5f) {
            buf[count++] = 30f;
        }
        float[] out = new float[count];
        System.arraycopy(buf, 0, out, 0, count);
        return out;
    }

    public static int alignDimension(int value, int alignment, int minVal, int maxVal) {
        int align = Math.max(2, alignment);
        if ((align & 1) != 0) align += 1;
        int clampedMin = ((minVal + align - 1) / align) * align;
        int clampedMax = (maxVal / align) * align;
        if (clampedMax < clampedMin) clampedMax = clampedMin;
        int v = Math.max(clampedMin, Math.min(clampedMax, value));
        int rounded = ((v + (align / 2)) / align) * align;
        return Math.max(clampedMin, Math.min(clampedMax, rounded));
    }

    public static int[] alignForEncoder(int width, int height, int alignment) {
        return alignForEncoder(width, height, alignment, alignment);
    }

    public static int[] alignForEncoder(int width, int height, int alignW, int alignH) {
        int safeW = width > 0 ? width : 1920;
        int safeH = height > 0 ? height : 1080;
        boolean portrait = safeH > safeW;
        int minW = portrait ? MIN_SHORT_EDGE : MIN_LONG_EDGE;
        int maxW = portrait ? MAX_ENCODER_SHORT_EDGE : MAX_ENCODER_LONG_EDGE;
        int minH = portrait ? MIN_LONG_EDGE : MIN_SHORT_EDGE;
        int maxH = portrait ? MAX_ENCODER_LONG_EDGE : MAX_ENCODER_SHORT_EDGE;
        if (safeW > maxW || safeH > maxH) {
            double scale = Math.min((double) maxW / safeW, (double) maxH / safeH);
            safeW = (int) Math.round(safeW * scale);
            safeH = (int) Math.round(safeH * scale);
        }
        return new int[]{
                alignDimension(safeW, alignW, minW, maxW),
                alignDimension(safeH, alignH, minH, maxH)
        };
    }

    public static float clampFps(float fps, float fallback) {
        if (!Float.isFinite(fps) || fps <= 0f) return fallback;
        return Math.max(MIN_FPS, Math.min(MAX_FPS, fps));
    }

    // ---- External display EDID / anisotropy & window snap geometry delegates ----

    public static final float ANISOTROPY_DPI_RATIO_THRESHOLD = WindowSnapGeometry.ANISOTROPY_DPI_RATIO_THRESHOLD;

    public static int[] alignExternalForcedSize(int width, int height) { return WindowSnapGeometry.alignExternalForcedSize(width, height); }
    public static boolean matchesDimensionsIgnoringRotation(int w1, int h1, int w2, int h2) { return WindowSnapGeometry.matchesDimensionsIgnoringRotation(w1, h1, w2, h2); }
    public static boolean isAnisotropicPixelDensity(float xDpi, float yDpi) { return WindowSnapGeometry.isAnisotropicPixelDensity(xDpi, yDpi); }
    public static boolean hasExternalPixelAnisotropy(
            int nativeW, int nativeH, float xDpi, float yDpi,
            int[] modeWidths, int[] modeHeights, boolean[] modeSynthetic) {
        return WindowSnapGeometry.hasExternalPixelAnisotropy(nativeW, nativeH, xDpi, yDpi, modeWidths, modeHeights, modeSynthetic);
    }
    public static boolean isMirroredPrimaryDisplayCollapse(
            int nativeW, int nativeH, int logicalW, int logicalH, int primaryW, int primaryH) {
        return WindowSnapGeometry.isMirroredPrimaryDisplayCollapse(nativeW, nativeH, logicalW, logicalH, primaryW, primaryH);
    }
    public static boolean shouldDisableScalingForNativeAnisotropy(
            int targetW, int targetH, int nativeW, int nativeH, boolean hasAnisotropy, int scalingModePref) {
        return WindowSnapGeometry.shouldDisableScalingForNativeAnisotropy(targetW, targetH, nativeW, nativeH, hasAnisotropy, scalingModePref);
    }

    public static int selectBestEdidModeIndex(
            int[] widths, int[] heights, float[] rates, int reqW, int reqH, float reqFps) {
        return selectBestEdidModeIndex(widths, heights, rates, null, reqW, reqH, reqFps);
    }

    public static int selectBestEdidModeIndex(
            int[] widths, int[] heights, float[] rates, boolean[] syntheticFlags,
            int reqW, int reqH, float reqFps) {
        return WindowSnapGeometry.selectBestEdidModeIndex(widths, heights, rates, syntheticFlags, reqW, reqH, reqFps);
    }

    public static int selectBestEdidModeForRefreshRate(
            int[] widths, int[] heights, float[] rates, int curW, int curH, float reqFps) {
        return WindowSnapGeometry.selectBestEdidModeForRefreshRate(widths, heights, rates, curW, curH, reqFps);
    }

    public static IntRect computeWorkArea(int canvasW, int canvasH, int canvasDpi) {
        return WindowSnapGeometry.computeWorkArea(canvasW, canvasH, canvasDpi);
    }

    public static IntRect computeWorkArea(int canvasW, int canvasH, int canvasDpi, int dockInsetDp) {
        return WindowSnapGeometry.computeWorkArea(canvasW, canvasH, canvasDpi, dockInsetDp);
    }

    public static IntRect computeInitialWindowFrame(
            WindowProfile profile, int cascadeIndex, int canvasW, int canvasH, int canvasDpi) {
        return WindowSnapGeometry.computeInitialWindowFrame(profile, cascadeIndex, canvasW, canvasH, canvasDpi);
    }

    public static IntRect computeInitialWindowFrame(
            WindowProfile profile, int cascadeIndex, int canvasW, int canvasH, int canvasDpi, int dockInsetDp) {
        return WindowSnapGeometry.computeInitialWindowFrame(profile, cascadeIndex, canvasW, canvasH, canvasDpi, dockInsetDp);
    }

    public static IntRect clampWindowFrame(IntRect raw, int canvasW, int canvasH, int canvasDpi) {
        return WindowSnapGeometry.clampWindowFrame(raw, canvasW, canvasH, canvasDpi);
    }

    public static IntRect computeSnapFrame(String presentation, int canvasW, int canvasH, int canvasDpi) {
        return WindowSnapGeometry.computeSnapFrame(presentation, canvasW, canvasH, canvasDpi);
    }

    public static IntRect computeSnapFrame(String presentation, int canvasW, int canvasH, int canvasDpi, int dockInsetDp) {
        return WindowSnapGeometry.computeSnapFrame(presentation, canvasW, canvasH, canvasDpi, dockInsetDp);
    }

    public static int[] computeContentBufferSize(IntRect windowFrame, int canvasDpi) {
        return computeContentBufferSize(windowFrame, canvasDpi, false);
    }

    public static int[] computeContentBufferSize(IntRect windowFrame, int canvasDpi, boolean fullscreen) {
        return WindowSnapGeometry.computeContentBufferSize(windowFrame, canvasDpi, fullscreen);
    }
}
