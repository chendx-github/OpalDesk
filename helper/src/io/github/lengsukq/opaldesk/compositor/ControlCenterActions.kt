package io.github.lengsukq.opaldesk.compositor

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.view.Window
import android.widget.Toast
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.lengsukq.opaldesk.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Standard public-API Control Center helpers for Local/External DeX:
 * - Activity window brightness control (zero extra permissions)
 * - Media playback transport via [AudioManager.dispatchMediaKeyEvent]
 * - Orientation lock (Auto / Landscape / Portrait)
 * - Full-screen ([ScreenCaptureFrame] `PixelCopy` freeze), focused-window
 *   ([LiveWindowPreviewRegistry]) and drag-selected region ([RegionScreenshotController]) shots
 *   saved to MediaStore Gallery (`Pictures/OpalDesk`) and copied to clipboard.
 */
internal val LocalDesktopCaptureWindow = staticCompositionLocalOf<Window?> { null }

object ControlCenterActions {
    private val mainHandler = Handler(Looper.getMainLooper())

    tailrec fun findActivity(ctx: Context?): Activity? = when (ctx) {
        is Activity -> ctx
        is ContextWrapper -> findActivity(ctx.baseContext)
        else -> null
    }

    fun isBrightnessAutomatic(ctx: Context): Boolean =
        (findActivity(ctx)?.window?.attributes?.screenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) < 0f

    fun readInitialBrightness(ctx: Context): Float {
        val act = findActivity(ctx)
        val overrideVal = act?.window?.attributes?.screenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (overrideVal in 0f..1f) return overrideVal
        val sys = runCatching {
            Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        }.getOrDefault(128)
        return (sys / 255f).coerceIn(0.08f, 1f)
    }

    fun applyWindowBrightness(ctx: Context, brightness: Float) {
        val win = findActivity(ctx)?.window ?: return
        val lp = win.attributes
        lp.screenBrightness = if (brightness < 0f) {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        } else {
            brightness.coerceIn(0.05f, 1.0f)
        }
        win.attributes = lp
    }

    fun readOrientationMode(ctx: Context): Int {
        return when (findActivity(ctx)?.requestedOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE -> 1
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT -> 2
            else -> 0
        }
    }

    fun applyOrientationMode(ctx: Context, mode: Int) {
        val act = findActivity(ctx) ?: return
        act.requestedOrientation = when (mode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    fun dispatchMediaKey(audioMgr: AudioManager?, keyCode: Int) {
        if (audioMgr == null) return
        val now = SystemClock.uptimeMillis()
        runCatching {
            audioMgr.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audioMgr.dispatchMediaKeyEvent(KeyEvent(now, now + 15L, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    fun captureFocusedWindowScreenshot(ctx: Context, windowId: Int) {
        if (windowId <= 0) {
            Toast.makeText(ctx, "当前没有可截取的焦点窗口", Toast.LENGTH_SHORT).show()
            return
        }
        val bmp = LiveWindowPreviewRegistry.captureScreenshot(windowId, maxLongEdge = 2400)
        if (bmp == null || bmp.isRecycled) {
            Toast.makeText(ctx, "无法获取当前窗口画面", Toast.LENGTH_SHORT).show()
            return
        }
        val copy = bmp.copy(Bitmap.Config.ARGB_8888, false) ?: bmp
        saveBitmapAsync(ctx.applicationContext, copy, prefix = "OpalDesk_Win")
    }

    /** A secure (`FLAG_SECURE`) or detached window has no frame to copy; [RegionScreenshotEditor] asks this too. */
    internal fun canCaptureDesktop(win: Window?): Boolean {
        if (win == null || win.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) return false
        val decor = win.decorView
        return decor.isAttachedToWindow && decor.isShown && decor.width > 0 && decor.height > 0
    }

    /**
     * Whole-desktop shot. The frame comes from the shared [ScreenCaptureFrame] `PixelCopy` helper:
     * window compositor output only, never `view.draw()` (see that file for the why).
     */
    fun captureDesktopScreenshot(ctx: Context, desktopWindow: Window? = null) {
        val appCtx = ctx.applicationContext
        ScreenCaptureFrame.capture(desktopWindow ?: findActivity(ctx)?.window) { frame, reason ->
            if (frame == null || frame.isRecycled) {
                runCatching { frame?.recycle() }
                val detail = if (reason == "no-window") "当前桌面画布尚未就绪" else "截屏失败 ($reason)"
                Toast.makeText(appCtx, detail, Toast.LENGTH_SHORT).show()
                return@capture
            }
            saveBitmapAsync(appCtx, frame, prefix = "OpalDesk_Desktop")
        }
    }

    /**
     * Ctrl+Alt+Q-style region snip (issue #14): freezes the composited desktop, lets the user drag
     * a marquee on the topmost workspace layer, then crops / saves / copies the selection. Needs a
     * mounted workspace host, so this is also the fallback entry when no keyboard focus exists.
     */
    fun captureRegionScreenshot(ctx: Context, source: String = "control_center") {
        RegionScreenshotController.request(ctx, source)
    }

    private fun saveBitmapAsync(appCtx: Context, bmp: Bitmap, prefix: String) {
        Thread({
            val uri = saveScreenshotToGallery(appCtx, bmp, newScreenshotFileName(prefix))
            if (!bmp.isRecycled) {
                runCatching { bmp.recycle() }
            }
            mainHandler.post {
                if (uri != null) {
                    val copied = runCatching {
                        val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newUri(appCtx.contentResolver, "OpalDesk Screenshot", uri))
                        cm != null
                    }.getOrDefault(false)
                    Toast.makeText(appCtx, appCtx.getString(if (copied) R.string.screenshot_saved_copied else R.string.screenshot_saved), Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(appCtx, R.string.screenshot_save_failed, Toast.LENGTH_LONG).show()
                }
            }
        }, "OpalScreenshotSave").start()
    }

    /** Timestamped PNG name shared by the app-private copy and the MediaStore gallery entry. */
    internal fun newScreenshotFileName(prefix: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return "${prefix}_$stamp.png"
    }

    /**
     * Publishes [bmp] into `Pictures/OpalDesk` through `MediaStore` (API 29+ `RELATIVE_PATH` +
     * `IS_PENDING`, so no runtime permission is required) and returns its `content://` URI, or null
     * when the write/publish failed (the row is deleted again so no empty entry lingers).
     */
    internal fun saveScreenshotToGallery(appCtx: Context, bmp: Bitmap, fileName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/OpalDesk")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = appCtx.contentResolver
        val uri = runCatching {
            resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        }.getOrNull()
            ?: return null
        return try {
            check(resolver.openOutputStream(uri)?.use { out ->
                val written = bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.flush()
                written
            } == true) { "Screenshot PNG write failed" }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                check(resolver.update(uri, done, null, null) > 0) { "Screenshot publish failed" }
            }
            uri
        } catch (_: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }
}
