package io.github.lengsukq.opaldesk.compositor

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Window
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore

/**
 * Frozen-frame grab of a whole OpalDesk host window through [PixelCopy] (issue #14 point 2).
 *
 * Why `PixelCopy` and never `view.draw(canvas)`: every managed app picture is a
 * [android.view.TextureView] (`GL_TEXTURE_EXTERNAL_OES`) hosted inside the compositor RenderNode
 * tree, and a texture is **not** part of the View display list — `draw()` would only paint the
 * wallpaper, chrome and rounded corners while the app content comes out empty. `PixelCopy` reads
 * the *window composition result*, so wallpaper + Dock + window chrome + live app picture are all
 * exactly what the user sees, and because the copy happens once, a playing video is frozen instead
 * of smearing while the user drags a selection.
 *
 * Known limitation, documented rather than fixed: content rendered by a host-side
 * [android.view.SurfaceView] sits below the window layer and is not part of the captured window
 * surface, so it appears as a black hole in the frozen frame (see `PeerCastToolbarController`, the
 * only host-side SurfaceView in the app). Guest apps that use SurfaceView internally are unaffected
 * because their whole display output already arrives as the host TextureView texture.
 */
internal object ScreenCaptureFrame {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * Main-thread confined latch: `PixelCopy` is asynchronous and a second request while one is in
     * flight would produce two racing frozen frames for the same marquee. Every read/write happens
     * on the main thread (request + callback both run there), so a plain field is enough.
     */
    private var inFlight = false

    fun isCapturing(): Boolean = inFlight

    /**
     * Captures one frame of [window] at its decor size. [onFrame] always runs on the main thread
     * with either a ready bitmap or a null bitmap plus a machine-readable [failure reason][reason].
     * Callers own the bitmap and must recycle it.
     */
    fun capture(window: Window?, onFrame: (frame: Bitmap?, reason: String?) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { capture(window, onFrame) }
            return
        }
        val decor = window?.decorView
        if (window == null || decor == null || decor.width <= 0 || decor.height <= 0) {
            onFrame(null, "no-window")
            return
        }
        if (inFlight) {
            onFrame(null, "capture-in-flight")
            return
        }
        val frame = runCatching {
            Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: run {
            onFrame(null, "bitmap-alloc-failed")
            return
        }
        val startedAt = SystemClock.uptimeMillis()
        inFlight = true
        runCatching {
            PixelCopy.request(window, frame, { result ->
                inFlight = false
                val costMs = SystemClock.uptimeMillis() - startedAt
                if (result == PixelCopy.SUCCESS) {
                    OpalLogStore.i(
                        "RegionShot",
                        "freeze ok=1 w=${frame.width} h=${frame.height} cost=${costMs}ms",
                    )
                    onFrame(frame, null)
                } else {
                    runCatching { frame.recycle() }
                    OpalLogStore.w("RegionShot", "freeze ok=0 pixelCopy=$result cost=${costMs}ms")
                    onFrame(null, "pixelcopy=$result")
                }
            }, mainHandler)
        }.onFailure {
            inFlight = false
            runCatching { frame.recycle() }
            OpalLogStore.w("RegionShot", "freeze ok=0 threw", it)
            onFrame(null, "throwable=${it.message}")
        }
    }
}
