package io.github.lengsukq.opaldesk.compositor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.widget.Toast
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream

/**
 * One live region screenshot marquee: the frozen frame plus where the request came from, so
 * `RegionShot` log lines can be reconciled per entry point (hotkey / Control Center / adb).
 */
internal class RegionScreenshotSession internal constructor(
    val frame: Bitmap,
    val hostId: Long,
    val source: String,
)

/** A committed region shot, kept only long enough to show the bottom-right thumbnail card. */
internal class RegionShotResult internal constructor(
    val shot: Bitmap,
    val galleryUri: Uri?,
    val fileName: String,
    val source: String,
)

/**
 * A mounted workspace surface (Display 0 DeX, HDMI/USB-C `Presentation`, cast host) that can freeze
 * its own window. The marquee, its coordinate space and its keyboard grab all belong to exactly one
 * host, so the host — not the controller — resolves window, context and popover dismissal.
 */
internal interface RegionCaptureHost {
    val hostId: Long
    val canvasWidthPx: Int
    val canvasHeightPx: Int
    fun requestFrame(onFrame: (frame: Bitmap?, reason: String?) -> Unit)
    fun dismissWorkspacePopovers()
}

/**
 * State machine + persistence for the Windows-style **Ctrl+Alt+Q** region snipping tool
 * (issue #14).
 *
 * Entry points, in priority order, all funnelling into [request]:
 * 1. `WorkstationKeyDispatcher.handleGlobalShortcut` → `GlobalShortcutAction.CaptureRegion`
 *    (only while a key actually reaches an OpalDesk host window — see the report);
 * 2. the Control Center action row ([ControlCenterActions.captureRegionScreenshot]);
 * 3. the runtime `ACTION_REGION_SCREENSHOT` broadcast registered by
 *    [RegionScreenshotLayerHost] for adb / automation acceptance runs.
 *
 * The marquee itself lives in [RegionScreenshotLayerHost] at the very top of the workspace z-order
 * and eats every pointer and key, so a half-finished selection can never leak input into a guest
 * window underneath.
 */
internal object RegionScreenshotController {

    /** adb entry point: `adb shell am broadcast -a <action> -p com.chendx.opaldesk`. */
    // Prefixed with this build's applicationId so the upstream io.github.lengsukq.opaldesk build's
    // runtime receiver never handles this fork's implicit broadcast.
    const val ACTION_REGION_SCREENSHOT = "com.chendx.opaldesk.REGION_SCREENSHOT"
    const val EXTRA_SOURCE = "source"

    private const val FILE_PREFIX = "OpalDesk_Region"

    private val hosts = RegionHostOwnership<RegionCaptureHost>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val _sessionFlow = MutableStateFlow<RegionScreenshotSession?>(null)
    val sessionFlow: StateFlow<RegionScreenshotSession?> = _sessionFlow.asStateFlow()

    private val _resultFlow = MutableStateFlow<RegionShotResult?>(null)
    val resultFlow: StateFlow<RegionShotResult?> = _resultFlow.asStateFlow()

    /**
     * Synchronous mirror of `sessionFlow.value != null` for the key dispatcher: `dispatchKeyEvent`
     * must not touch coroutine/StateFlow machinery on the input thread path.
     */
    @Volatile
    private var selecting = false

    fun isSelecting(): Boolean = selecting

    fun hostCount(): Int = hosts.size

    /**
     * Last accepted/refused [request] source and when it happened. The self-test reports it so a user
     * can tell "the hotkey never arrived" from "the hotkey arrived and the marquee opened".
     */
    @Volatile
    internal var lastRequestSource: String? = null
        private set

    @Volatile
    internal var lastRequestAtMs: Long = 0L
        private set

    fun attachHost(host: RegionCaptureHost) {
        // A second host taking ownership must not strand a marquee that nothing renders anymore.
        if (hosts.owner() != null && !hosts.isOwner(host)) cancelActiveSession("host-switch")
        hosts.attach(host)
        OpalLogStore.i("RegionShot", "attach host=${host.hostId} owners=${hosts.size}")
    }

    fun detachHost(host: RegionCaptureHost) {
        val owned = hosts.detach(host)
        if (owned) cancelActiveSession("host-detached")
        OpalLogStore.i("RegionShot", "detach host=${host.hostId} wasOwner=$owned owners=${hosts.size}")
    }

    fun isHostOwner(host: RegionCaptureHost): Boolean = hosts.isOwner(host)

    /**
     * Starts one marquee. Returns true only when a frame request was actually handed to the host.
     *
     * TODO(bridge-evdev): a focus-independent global hotkey needs the shell-privileged daemon, not
     * this lane. `Ctrl+Alt+Q` only fires while a key event reaches an OpalDesk host window; a guest
     * `OpalWin-*` display that owns keyboard focus (external `Presentation` running
     * `FLAG_NOT_FOCUSABLE`, see `WorkstationKeyDispatcher.resolveCompositorWindowFocusFlags`) keeps
     * the host dispatcher blind, exactly as issue #14 describes. The macdesk-proven shape is an evdev
     * side-channel in the daemon (`~/code/java/android/macdesk/.../server/HotkeyWatcher.java`):
     *  - node discovery from `/proc/bus/input/devices` (per-device KEY capability bitmap must contain
     *    KEY_Q + KEY_LEFTCTRL/KEY_RIGHTCTRL + KEY_LEFTALT/KEY_RIGHTALT), `getevent -pl` fallback when
     *    the shell domain cannot read `/proc`;
     *  - one blocking `read()` thread per `/dev/input/eventN` node (no polling, no `getevent` fork),
     *    per-device CTRL+ALT+Q chord state machine with an 800 ms chord window, 300 ms debounce, 2 s
     *    rescan, and OpalDesk's own `OpalDesk Virtual*` UHID devices excluded by name prefix;
     *  - delivery back to the host as a new daemon→helper callback (`BridgeProtocol` transaction code +
     *    `BridgeBinderService`/`HelperClientBridge` registration) feeding a `BridgeClient` StateFlow
     *    that ends up here with `source = "daemon_evdev"` and `context = null`.
     * Owned by the daemon `daemon/input` + `daemon/ipc` lanes; the host-side consumer is ready.
     */
    fun request(context: Context?, source: String): Boolean {
        val host = hosts.owner()
        lastRequestSource = source
        lastRequestAtMs = android.os.SystemClock.uptimeMillis()
        if (host == null) {
            OpalLogStore.w("RegionShot", "request ok=0 reason=no-host source=$source")
            toast(resolveContext(context), R.string.region_shot_unavailable)
            return false
        }
        if (selecting || ScreenCaptureFrame.isCapturing()) {
            OpalLogStore.i("RegionShot", "request ignored reason=already-live source=$source")
            return false
        }
        if (host.canvasWidthPx <= 0 || host.canvasHeightPx <= 0) {
            // The host window is not laid out yet: a freeze would be zero-sized and the marquee would
            // have no coordinate space to clamp into.
            OpalLogStore.w("RegionShot", "request ok=0 reason=canvas-not-ready source=$source")
            toast(resolveContext(context), R.string.region_shot_unavailable)
            return false
        }
        host.dismissWorkspacePopovers()
        OpalLogStore.i("RegionShot", "request host=${host.hostId} source=$source")
        host.requestFrame { frame, reason ->
            if (frame == null || frame.isRecycled) {
                OpalLogStore.w("RegionShot", "freeze failed reason=$reason source=$source")
                runCatching { frame?.recycle() }
                toast(resolveContext(context), R.string.region_shot_capture_failed)
                return@requestFrame
            }
            publishSession(RegionScreenshotSession(frame, host.hostId, source))
        }
        return true
    }

    private fun resolveContext(context: Context?): Context? = context ?: BridgeClient.appContext

    private fun publishSession(session: RegionScreenshotSession) {
        // A fresh marquee supersedes the previous result card (macdesk parity: `showSnip` first
        // dismisses the preview), otherwise both would fight for the same bottom-right corner.
        dismissResult()
        val previous = _sessionFlow.value
        _sessionFlow.value = session
        if (previous != null && previous.frame !== session.frame) {
            runCatching { previous.frame.recycle() }
        }
        selecting = true
    }

    fun cancelActiveSession(reason: String) {
        if (!selecting && _sessionFlow.value == null) return
        selecting = false
        val previous = _sessionFlow.value
        _sessionFlow.value = null
        runCatching { previous?.frame?.recycle() }
        OpalLogStore.i("RegionShot", "cancel reason=$reason")
    }

    /**
     * Host-level key gate, called first from `WorkstationKeyDispatcher.handleGlobalShortcut` so the
     * marquee keeps the whole keyboard while a selection is live. Returns true when the event was
     * consumed here and must not be forwarded to the guest display.
     */
    fun handleHostKey(event: KeyEvent): Boolean = when (RegionScreenshotKeyPolicy.resolveSelectionKey(
        selecting = selecting,
        isEscapeLike = event.keyCode == KeyEvent.KEYCODE_ESCAPE || event.keyCode == KeyEvent.KEYCODE_BACK,
        isActionDown = event.action == KeyEvent.ACTION_DOWN,
        isAutoRepeat = event.repeatCount > 0,
    )) {
        RegionKeyDecision.NOT_SELECTING -> false
        RegionKeyDecision.CONSUME -> true
        RegionKeyDecision.CANCEL -> {
            cancelActiveSession(if (event.keyCode == KeyEvent.KEYCODE_BACK) "back" else "esc")
            true
        }
    }

    /**
     * Releases the pointer: crop the frozen frame in frame coordinates, recycle it, then hand the
     * crop to [persistOffMain] while the marquee is already gone.
     */
    fun commit(
        context: Context,
        session: RegionScreenshotSession,
        outcome: RegionCommitOutcome,
        overlayW: Int,
        overlayH: Int,
    ) {
        selecting = false
        if (_sessionFlow.value === session) _sessionFlow.value = null
        val frame = session.frame
        val crop = if (frame.isRecycled) null else when (outcome) {
            RegionCommitOutcome.FullFrame -> RegionCropBox(0, 0, frame.width, frame.height)
            is RegionCommitOutcome.Area ->
                RegionSelectGeometry.bitmapCropBox(outcome.box, overlayW, overlayH, frame.width, frame.height)
            RegionCommitOutcome.TooSmall -> null
        }
        if (crop == null) {
            runCatching { frame.recycle() }
            OpalLogStore.i("RegionShot", "commit ok=0 reason=no-area source=${session.source}")
            toast(context, R.string.region_shot_capture_failed)
            return
        }
        val cut = cropFrame(frame, crop)
        runCatching { frame.recycle() }
        if (cut == null) {
            OpalLogStore.i("RegionShot", "commit ok=0 reason=crop-failed source=${session.source}")
            toast(context, R.string.region_shot_capture_failed)
            return
        }
        OpalLogStore.i(
            "RegionShot",
            "commit ok=1 x=${crop.left} y=${crop.top} w=${crop.width} h=${crop.height} " +
                "frame=${session.frame.width}x${session.frame.height} source=${session.source}",
        )
        persistOffMain(context, cut, session.source)
    }

    private fun cropFrame(frame: Bitmap, crop: RegionCropBox): Bitmap? {
        val cut = runCatching {
            Bitmap.createBitmap(frame, crop.left, crop.top, crop.width, crop.height)
        }.getOrNull() ?: return null
        // A whole-frame crop returns the *same* object, which the caller recycles immediately after;
        // the thumbnail and the PNG writer need an independent bitmap.
        if (cut !== frame) return cut
        return runCatching { frame.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
    }

    /**
     * Writes the PNG into the app-private `Pictures` folder first (no permission, always possible),
     * then tries the system gallery through [ControlCenterActions.saveScreenshotToGallery] (API 29+
     * scoped storage, also permission-free), then copies to the clipboard and shows the thumbnail
     * card. Runs the I/O off the main thread exactly like the whole-screen path.
     */
    private fun persistOffMain(context: Context, cut: Bitmap, source: String) {
        val appCtx = context.applicationContext
        val fileName = ControlCenterActions.newScreenshotFileName(FILE_PREFIX)
        Thread({
            var privatePath: String? = null
            var bytes = 0L
            runCatching {
                val dir = appCtx.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                    ?: File(appCtx.filesDir, "Pictures").apply { if (!exists()) mkdirs() }
                val out = File(dir, fileName)
                FileOutputStream(out).use { cut.compress(Bitmap.CompressFormat.PNG, 100, it) }
                if (out.isFile) {
                    privatePath = out.absolutePath
                    bytes = out.length()
                }
            }.onFailure {
                OpalLogStore.w("RegionShot", "private write failed name=$fileName", it)
            }
            val galleryUri = ControlCenterActions.saveScreenshotToGallery(appCtx, cut, fileName)
            OpalLogStore.i(
                "RegionShot",
                "saved name=$fileName bytes=$bytes private=${privatePath != null} gallery=${galleryUri != null} source=$source",
            )
            mainHandler.post {
                val copied = copyToClipboard(appCtx, galleryUri, privatePath ?: fileName)
                val result = RegionShotResult(
                    shot = cut,
                    galleryUri = galleryUri,
                    fileName = fileName,
                    source = source,
                )
                replaceResult(result)
                Toast.makeText(
                    appCtx,
                    when {
                        galleryUri != null -> R.string.region_shot_saved_gallery
                        privatePath != null -> R.string.region_shot_saved_private
                        else -> R.string.screenshot_save_failed
                    },
                    Toast.LENGTH_LONG,
                ).show()
                if (!copied) {
                    OpalLogStore.w("RegionShot", "clipboard failed name=$fileName")
                }
            }
        }, "OpalRegionShotSave").start()
    }

    /** Prefers the gallery `content://` URI so other apps paste a real image, else the file path. */
    private fun copyToClipboard(appCtx: Context, galleryUri: Uri?, pathOrName: String): Boolean =
        runCatching {
            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            val clip = if (galleryUri != null) {
                ClipData.newUri(appCtx.contentResolver, appCtx.getString(R.string.region_shot_clip_label), galleryUri)
            } else {
                ClipData.newPlainText(appCtx.getString(R.string.region_shot_clip_label), pathOrName)
            }
            cm.setPrimaryClip(clip)
            true
        }.getOrDefault(false)

    private fun replaceResult(next: RegionShotResult) {
        val previous = _resultFlow.value
        _resultFlow.value = next
        recycleShot(previous)
    }

    /** Dismisses the thumbnail card (tap on it or its auto-hide timeout). */
    fun dismissResult() {
        val previous = _resultFlow.value
        _resultFlow.value = null
        recycleShot(previous)
    }

    private fun recycleShot(result: RegionShotResult?) {
        if (result == null || result.shot.isRecycled) return
        runCatching { result.shot.recycle() }
    }

    private fun toast(context: Context?, resId: Int) {
        val ctx = context ?: return
        mainHandler.post { Toast.makeText(ctx, resId, Toast.LENGTH_SHORT).show() }
    }
}
