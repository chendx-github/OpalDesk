package io.github.lengsukq.opaldesk.fileshelf

import android.app.ActivityOptions
import android.app.ActivityManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Process
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.protocol.CompositorWindow

internal object FileShelfDelivery {
    fun isEligible(window: CompositorWindow): Boolean =
        window.isLive && !window.isMinimized && window.displayId > 0 &&
            window.userId == Process.myUid() / 100000

    private fun intent(items: List<ShelfFile>): Intent? {
        if (items.isEmpty() || items.any { it.uri.scheme != "content" }) return null
        val uris = items.map { it.uri }
        return Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = FileShelfPolicy.shareMime(items.map { it.mime })
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.single())
            else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            clipData = ClipData.newRawUri(items.first().name, uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun share(ctx: Context, items: List<ShelfFile>): Boolean {
        val request = intent(items) ?: return false
        return runCatching {
            ctx.startActivity(Intent.createChooser(request, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    /** Verify the live identity again; never silently redirect a targeted drop to another display. */
    fun shareTo(ctx: Context, target: CompositorWindow, items: List<ShelfFile>): Boolean {
        val live = BridgeClient.sceneFlow.value.windows.firstOrNull { it.windowId == target.windowId } ?: return false
        if (!BridgeClient.statusFlow.value.connected || !isEligible(live) ||
            live.displayId != target.displayId || live.pkg != target.pkg || live.userId != target.userId ||
            live.taskId != target.taskId) return false
        val request = intent(items)?.setPackage(live.pkg) ?: return false
        return runCatching {
            val manager = ctx.getSystemService(ActivityManager::class.java) ?: return false
            if (!manager.isActivityStartAllowedOnDisplay(ctx, live.displayId, request)) return false
            ctx.startActivity(request, ActivityOptions.makeBasic().setLaunchDisplayId(live.displayId).toBundle())
            true
        }.getOrDefault(false)
    }
}
