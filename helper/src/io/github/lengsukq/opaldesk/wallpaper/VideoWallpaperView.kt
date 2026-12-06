package io.github.lengsukq.opaldesk.wallpaper

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.PowerManager
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.lengsukq.opaldesk.BridgeClient

object WallpaperPlaybackPolicy {
    fun allows(fullscreen: Boolean, casting: Boolean, memoryPressure: Int, powerSave: Boolean, hot: Boolean): Boolean =
        !fullscreen && !casting && memoryPressure < 2 && !powerSave && !hot
}

/** At most one decoder across all desktop displays and wallpaper previews. */
private object DecoderLease {
    private var owner: VideoWallpaperView? = null
    @Synchronized fun acquire(token: VideoWallpaperView): Boolean {
        if (owner != null && owner !== token) {
            if (!token.preview || owner?.preview == true) return false
            owner?.yieldDecoder()
        }
        owner = token
        return true
    }
    @Synchronized fun release(token: VideoWallpaperView) { if (owner === token) owner = null }
}

class VideoWallpaperView(context: Context, private val asset: VideoWallpaperAsset, internal val preview: Boolean = false) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var failed = false
    private val power = context.getSystemService(PowerManager::class.java)
    private val retry = Runnable { refresh() }

    init {
        isOpaque = false
        alpha = 0f
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        surfaceTextureListener = this
    }
    private fun refresh() {
        removeCallbacks(retry)
        if (!isAttachedToWindow || windowVisibility != VISIBLE || !isAvailable || failed) { stop(); return }
        val allowed = WallpaperPlaybackPolicy.allows(false, BridgeClient.remoteStatusFlow.value.connected,
            BridgeClient.sceneFlow.value.memoryPressure,
            power?.isPowerSaveMode == true,
            (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE)
        if (!allowed) stop()
        else if (player == null && DecoderLease.acquire(this)) {
            try {
                val texture = surfaceTexture ?: error("No texture")
                val output = Surface(texture)
                surface = output
                val mp = MediaPlayer()
                player = mp
                mp.setDataSource(asset.video.absolutePath)
                mp.setSurface(output)
                mp.isLooping = true
                mp.setVolume(0f, 0f)
                mp.setOnVideoSizeChangedListener { p, w, h -> if (player === p) crop(w, h) }
                mp.setOnPreparedListener { p ->
                    if (player === p) runCatching { crop(p.videoWidth, p.videoHeight); p.start() }.onFailure { fail() }
                }
                mp.setOnErrorListener { p, _, _ -> if (player === p) fail(); true }
                mp.prepareAsync()
            } catch (_: Exception) { fail() }
        }
        if (!failed) postDelayed(retry, 2000)
    }
    private fun crop(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || width <= 0 || height <= 0) return
        val scale = maxOf(width.toFloat() / w, height.toFloat() / h)
        setTransform(Matrix().apply { setScale(w * scale / width, h * scale / height, width / 2f, height / 2f) })
    }
    private fun fail() { failed = true; stop() }
    internal fun yieldDecoder() {
        stop()
        if (isAttachedToWindow && windowVisibility == VISIBLE) postDelayed(retry, 2000)
    }
    private fun stop() {
        removeCallbacks(retry)
        alpha = 0f
        val old = player
        player = null
        runCatching { old?.release() }
        surface?.release()
        surface = null
        DecoderLease.release(this)
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(retry) }
    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) post(retry) else stop()
    }
    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) { refresh() }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        player?.let { runCatching { crop(it.videoWidth, it.videoHeight) } }
    }
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { stop(); return true }
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) { if (player != null && alpha == 0f) alpha = 1f }
}

@Composable
fun VideoWallpaperLayer(asset: VideoWallpaperAsset, modifier: Modifier = Modifier) {
    key(asset.id) { AndroidView(factory = { VideoWallpaperView(it, asset) }, modifier = modifier) }
}
