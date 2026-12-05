package io.github.lengsukq.opaldesk.fileshelf

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.coroutines.coroutineContext

internal data class ShelfFile(
    val id: String, val name: String, val mime: String, val uri: Uri,
    val cachedBytes: Long = 0, val cached: Boolean = false, val ownsGrant: Boolean = false,
)

/** App-private bounded shelf. Persistable document grants are reused; transient shares are copied. */
internal object FileShelfStore {
    private val lock = Mutex()
    private val state = MutableStateFlow<List<ShelfFile>>(emptyList())
    val files = state.asStateFlow()
    private var loaded = false

    private fun root(ctx: Context) = File(ctx.cacheDir, "file_shelf")
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("opal_file_shelf", Context.MODE_PRIVATE)

    suspend fun load(ctx: Context) = withContext(Dispatchers.IO) {
        lock.withLock { loadLocked(ctx.applicationContext) }
    }

    private fun loadLocked(ctx: Context) {
        if (loaded) return
        val json = runCatching { JSONArray(prefs(ctx).getString("items", "[]")) }.getOrDefault(JSONArray())
        val restored = mutableListOf<ShelfFile>()
        for (i in 0 until minOf(json.length(), FileShelfPolicy.MAX_ITEMS)) {
            val obj = json.optJSONObject(i) ?: continue
            val id = obj.optString("id")
            if (runCatching { UUID.fromString(id) }.isFailure) continue
            val name = FileShelfPolicy.safeName(obj.optString("name"))
            val cached = obj.optBoolean("cached")
            val uri = Uri.parse(obj.optString("uri"))
            val file = File(File(root(ctx), id), name)
            if (cached && !file.isFile) continue
            if (!cached && ctx.contentResolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }) continue
            if (uri.scheme != "content") continue
            restored += ShelfFile(id, name, obj.optString("mime", "application/octet-stream"), uri,
                if (cached) file.length() else 0, cached, obj.optBoolean("ownsGrant"))
        }
        state.value = restored
        val retained = restored.filter { it.cached }.map { it.id }.toSet()
        root(ctx).listFiles()?.filter { it.name !in retained }?.forEach { it.deleteRecursively() }
        saveLocked(ctx, restored)
        loaded = true
    }

    private fun saveLocked(ctx: Context, items: List<ShelfFile>): Boolean {
        val array = JSONArray()
        items.forEach {
            array.put(JSONObject().put("id", it.id).put("name", it.name).put("mime", it.mime)
                .put("uri", it.uri.toString()).put("cached", it.cached).put("ownsGrant", it.ownsGrant))
        }
        return prefs(ctx).edit().putString("items", array.toString()).commit()
    }

    suspend fun add(ctx: Context, uris: List<Uri>, persistable: Boolean): Int = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        lock.withLock {
            loadLocked(app)
            var added = 0
            for (uri in uris.distinct().take(FileShelfPolicy.MAX_ITEMS)) {
                coroutineContext.ensureActive()
                val before = state.value
                if (before.size >= FileShelfPolicy.MAX_ITEMS) break
                if (uri.scheme != "content" || uri.authority == "${app.packageName}.fileprovider" ||
                    before.any { !it.cached && it.uri == uri }) continue
                val item = try { prepare(app, uri, persistable, before.sumOf { it.cachedBytes }) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null } ?: continue
                val next = before + item
                if (saveLocked(app, next)) {
                    state.value = next
                    added++
                } else {
                    dispose(app, item)
                }
            }
            added
        }
    }

    private suspend fun prepare(ctx: Context, uri: Uri, persistable: Boolean, cachedBytes: Long): ShelfFile? {
        val resolver = ctx.contentResolver
        val rawName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        val name = FileShelfPolicy.safeName(rawName)
        val mime = runCatching { resolver.getType(uri) }.getOrNull() ?: "application/octet-stream"
        val id = UUID.randomUUID().toString()
        if (persistable) {
            val hadGrant = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
            val granted = hadGrant || runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            }.getOrDefault(false)
            if (granted) return ShelfFile(id, name, mime, uri, ownsGrant = !hadGrant)
        }
        val allowance = FileShelfPolicy.copyAllowance(cachedBytes)
        if (allowance <= 0) return null
        val dir = File(root(ctx), id)
        val destination = File(dir, name)
        if (!dir.mkdirs()) return null
        var completed = false
        try {
            var bytes = 0L
            resolver.openInputStream(uri)?.use { input ->
                destination.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                        if (bytes > allowance) return null
                        output.write(buffer, 0, count)
                    }
                }
            } ?: return null
            val local = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", destination)
            completed = true
            return ShelfFile(id, name, mime, local, bytes, cached = true)
        } finally {
            if (!completed) dir.deleteRecursively()
        }
    }

    suspend fun remove(ctx: Context, ids: Set<String>) = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        lock.withLock {
            loadLocked(app)
            val old = state.value
            val next = old.filterNot { it.id in ids }
            if (saveLocked(app, next)) {
                state.value = next
                old.filter { it.id in ids }.forEach { dispose(app, it) }
            }
        }
    }

    private fun dispose(ctx: Context, item: ShelfFile) {
        if (item.cached) File(root(ctx), item.id).deleteRecursively()
        else if (item.ownsGrant) runCatching {
            ctx.contentResolver.releasePersistableUriPermission(item.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
