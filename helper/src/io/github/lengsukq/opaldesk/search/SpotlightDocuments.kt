package io.github.lengsukq.opaldesk.search

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.ContentUris
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.widget.Toast
import io.github.lengsukq.opaldesk.fileshelf.ShelfFile
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors

internal object SpotlightDocuments {
    val revision = MutableStateFlow(0L)
    private val executor = Executors.newFixedThreadPool(2)
    private const val TTL_MS = 45_000L
    private const val MAX_ENTRIES = 20_000
    private data class Index(val signature: String, val at: Long, val items: List<SpotlightItem>)
    @Volatile private var cache: Index? = null
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("spotlight_documents", Context.MODE_PRIVATE)
    fun roots(ctx: Context): Set<String> = prefs(ctx).getStringSet("roots", emptySet()).orEmpty().toSet()
    private fun ownedRoots(ctx: Context): Set<String> =
        prefs(ctx).getStringSet("ownedRoots", emptySet()).orEmpty().toSet()
    fun mediaEnabled(ctx: Context) = prefs(ctx).getBoolean("media", false)
    fun enableMedia(ctx: Context) {
        prefs(ctx).edit().putBoolean("media", true).apply()
        invalidate()
    }
    fun disableMedia(ctx: Context) {
        prefs(ctx).edit().putBoolean("media", false).apply()
        invalidate()
    }
    fun invalidate() { cache = null; revision.value++ }
    fun rememberRoot(ctx: Context, uri: Uri, newlyGranted: Boolean) {
        val updated = roots(ctx) + uri.toString()
        val owned = if (newlyGranted) ownedRoots(ctx) + uri.toString() else ownedRoots(ctx)
        prefs(ctx).edit().putStringSet("roots", updated).putStringSet("ownedRoots", owned).apply()
        invalidate()
    }
    fun forgetRoot(ctx: Context, raw: String) {
        val owned = ownedRoots(ctx)
        prefs(ctx).edit().putStringSet("roots", roots(ctx) - raw)
            .putStringSet("ownedRoots", owned - raw).apply()
        if (raw in owned) runCatching {
            ctx.contentResolver.releasePersistableUriPermission(Uri.parse(raw), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        invalidate()
    }
    fun forgetRoots(ctx: Context) { roots(ctx).forEach { forgetRoot(ctx, it) } }
    fun rootLabel(raw: String): String = runCatching {
        DocumentsContract.getTreeDocumentId(Uri.parse(raw)).replace(':', '/')
    }.getOrDefault(raw)
    private fun authorizedRoots(ctx: Context) = ctx.contentResolver.persistedUriPermissions
        .filter { it.isReadPermission }.map { it.uri.toString() }.toSet().intersect(roots(ctx))
    private fun mediaPermissions(): List<String> = if (Build.VERSION.SDK_INT >= 33)
        listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_AUDIO") +
            if (Build.VERSION.SDK_INT >= 34) listOf("android.permission.READ_MEDIA_VISUAL_USER_SELECTED") else emptyList()
        else listOf("android.permission.READ_EXTERNAL_STORAGE")
    fun permissionRequest() = mediaPermissions().toTypedArray()
    private fun mediaSignature(ctx: Context) = mediaPermissions().filter {
        ctx.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }.joinToString(",")
    suspend fun search(ctx: Context, query: String): List<SpotlightItem> = suspendCancellableCoroutine { continuation ->
        val q = query.trim()
        if (q.isEmpty()) { continuation.resumeWith(Result.success(emptyList())); return@suspendCancellableCoroutine }
        val app = ctx.applicationContext
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        executor.execute {
            val result = runCatching {
                signal.throwIfCanceled()
                val roots = authorizedRoots(app)
                val media = mediaEnabled(app)
                val rev = revision.value
                val signature = roots.sorted().joinToString("|") + "#$media:${mediaSignature(app)}:$rev"
                val previous = cache
                val entries = if (previous != null && previous.signature == signature &&
                    SystemClock.elapsedRealtime() - previous.at < TTL_MS) previous.items
                else {
                    val items = buildIndex(app, roots, media, signal)
                    signal.throwIfCanceled()
                    if (rev == revision.value) cache = Index(signature, SystemClock.elapsedRealtime(), items)
                    items
                }
                signal.throwIfCanceled()
                OpalSpotlightEngine.search(entries, q, maxResults = 120).map { it.item }
            }
            if (continuation.isActive) continuation.resumeWith(result)
        }
    }
    private fun buildIndex(ctx: Context, roots: Set<String>, media: Boolean, signal: CancellationSignal): List<SpotlightItem> {
        val resolver = ctx.contentResolver
        val output = linkedMapOf<String, SpotlightItem>()
        fun add(uri: Uri, name: String, mime: String, path: String) {
            val value = uri.toString()
            output[value] = SpotlightItem("file:$value", SpotlightCategory.LOCAL_FILE, name,
                subtitle = listOf(path, mime).filter { it.isNotBlank() }.joinToString(" · "),
                keywords = listOf(path, mime), payload = value)
        }
        // Per-source budget prevents one large library from starving other providers.
        if (media) {
            val collections = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
            for (collection in collections) {
                signal.throwIfCanceled()
                try {
                    val cols = arrayOf("_id", "_display_name", "mime_type", "relative_path")
                    resolver.query(collection, cols, null, null, "date_modified DESC", signal)?.use { cursor ->
                        var count = 0
                        while (count < 3000 && cursor.moveToNext()) {
                            signal.throwIfCanceled()
                            count++
                            add(ContentUris.withAppendedId(collection, cursor.getLong(0)), cursor.getString(1) ?: continue,
                                cursor.getString(2).orEmpty(), cursor.getString(3).orEmpty())
                        }
                    }
                } catch (e: android.os.OperationCanceledException) { throw e }
                catch (_: Exception) { /* Permission or provider unavailable. */ }
            }
        }
        val rootBudget = (MAX_ENTRIES / roots.size.coerceAtLeast(1)).coerceAtLeast(500)
        for (root in roots.sorted()) {
            signal.throwIfCanceled()
            val tree = Uri.parse(root)
            val queue = ArrayDeque<Pair<String, String>>()
            val seen = hashSetOf<String>()
            val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: continue
            queue.add(rootId to rootLabel(root))
            var visited = 0
            while (queue.isNotEmpty() && visited < rootBudget && output.size < MAX_ENTRIES) {
                signal.throwIfCanceled()
                val (parent, path) = queue.removeFirst()
                if (!seen.add(parent)) continue
                try {
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
                    resolver.query(children, arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                    ), null, null, null, signal)?.use { cursor ->
                        while (visited < rootBudget && output.size < MAX_ENTRIES && cursor.moveToNext()) {
                            signal.throwIfCanceled()
                            visited++
                            val id = cursor.getString(0) ?: continue
                            val name = cursor.getString(1) ?: continue
                            val mime = cursor.getString(2).orEmpty()
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                if (queue.size < rootBudget) queue.add(id to "$path/$name")
                            } else add(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, mime, path)
                        }
                    }
                } catch (e: android.os.OperationCanceledException) { throw e }
                catch (_: Exception) { /* Revoked or unavailable provider. */ }
            }
        }
        return output.values.toList()
    }
    private fun authorizedUri(ctx: Context, payload: String): Uri {
        val uri = Uri.parse(payload)
        require(uri.scheme == "content")
        if (DocumentsContract.isTreeUri(uri)) {
            val root = DocumentsContract.buildTreeDocumentUri(uri.authority ?: error("Missing authority"), DocumentsContract.getTreeDocumentId(uri))
            require(root.toString() in authorizedRoots(ctx))
        } else {
            require(uri.authority == MediaStore.AUTHORITY && mediaEnabled(ctx))
        }
        return uri
    }
    fun shelfFile(ctx: Context, item: SpotlightItem): ShelfFile? = runCatching {
        val uri = authorizedUri(ctx, item.payload)
        ShelfFile(item.id, item.title, ctx.contentResolver.getType(uri) ?: "application/octet-stream", uri)
    }.getOrNull()
    private fun launch(ctx: Context, intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Prefer the workstation's physical display when the system permits it.
        val displayId = runCatching { ctx.display?.displayId }.getOrNull() ?: 0
        val manager = ctx.getSystemService(ActivityManager::class.java)
        if (displayId != 0 && manager?.isActivityStartAllowedOnDisplay(ctx, displayId, intent) == true)
            ctx.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle())
        else ctx.startActivity(intent)
    }
    suspend fun openInWorkspace(ctx: Context, item: SpotlightItem, windows: List<io.github.lengsukq.opaldesk.protocol.CompositorWindow>): Boolean {
        val shelf = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { shelfFile(ctx, item) } ?: return false
        val handlers = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(shelf.uri, shelf.mime)
            runCatching { ctx.packageManager.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                .map { it.activityInfo.packageName }.toSet() }.getOrDefault(emptySet())
        }
        val delivery = io.github.lengsukq.opaldesk.fileshelf.FileShelfDelivery
        val target = windows.filter { delivery.isEligible(it) && it.pkg in handlers }
            .sortedWith(compareByDescending<io.github.lengsukq.opaldesk.protocol.CompositorWindow> { it.focused }.thenByDescending { it.zOrder }).firstOrNull()
        if (target != null) {
            when (delivery.openTo(ctx, target, shelf)) {
                io.github.lengsukq.opaldesk.fileshelf.FileShelfDelivery.Result.REQUESTED,
                io.github.lengsukq.opaldesk.fileshelf.FileShelfDelivery.Result.UNVERIFIED -> return true
                else -> Unit
            }
        }
        return open(ctx, item.payload)
    }
    fun open(ctx: Context, payload: String): Boolean = runCatching {
        val uri = authorizedUri(ctx, payload)
        val mime = ctx.contentResolver.getType(uri) ?: "application/octet-stream"
        launch(ctx, Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        true
    }.getOrDefault(false)
    fun share(ctx: Context, payload: String): Boolean = runCatching {
        val uri = authorizedUri(ctx, payload)
        val intent = Intent(Intent.ACTION_SEND).setType(ctx.contentResolver.getType(uri) ?: "application/octet-stream")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = android.content.ClipData.newRawUri("File", uri)
        launch(ctx, Intent.createChooser(intent, null))
        true
    }.getOrDefault(false)
    fun addToShelf(ctx: Context, payload: String): Boolean = runCatching {
        val uri = authorizedUri(ctx, payload)
        val intent = Intent(ctx, io.github.lengsukq.opaldesk.fileshelf.FileShelfImportActivity::class.java)
            .setAction(Intent.ACTION_SEND).setType(ctx.contentResolver.getType(uri) ?: "application/octet-stream")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = android.content.ClipData.newRawUri("File", uri)
        launch(ctx, intent)
        true
    }.getOrDefault(false)
}

class SpotlightDirectoryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        if (intent.getBooleanExtra("media", false)) {
            requestPermissions(SpotlightDocuments.permissionRequest(), 2)
        } else try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 1)
        } catch (_: Exception) { finish() }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2 && grantResults.any { it == android.content.pm.PackageManager.PERMISSION_GRANTED })
            SpotlightDocuments.enableMedia(this)
        finish()
    }
    @Deprecated("Platform activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) data?.data?.let { uri ->
            runCatching {
                val hadGrant = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                SpotlightDocuments.rememberRoot(this, uri, !hadGrant)
            }.onFailure { Toast.makeText(this, if (resources.configuration.locales[0].language == "zh") "未获得目录访问授权" else "Folder access was not granted", Toast.LENGTH_SHORT).show() }
        }
        finish()
    }
}
