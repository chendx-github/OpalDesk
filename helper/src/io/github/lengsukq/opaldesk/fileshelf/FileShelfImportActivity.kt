package io.github.lengsukq.opaldesk.fileshelf

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import io.github.lengsukq.opaldesk.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Explicit file selection or a user-confirmed Android share destination. */
class FileShelfImportActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val uris = incomingUris(intent)
            if (uris.isEmpty()) { finish(); return }
            AlertDialog.Builder(this)
                .setTitle(R.string.file_shelf_title)
                .setMessage(getString(R.string.file_shelf_import_confirm, uris.size))
                .setPositiveButton(android.R.string.ok) { _, _ -> import(uris, false) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                .setOnCancelListener { finish() }.show()
        } else {
            if (savedInstanceState != null) return
            try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }, PICK)
            } catch (_: Exception) {
                Toast.makeText(this, R.string.file_shelf_failed, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    @Deprecated("Activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK) return
        if (resultCode != RESULT_OK || data == null) { finish(); return }
        import(incomingUris(data), data.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0)
    }

    private fun import(uris: List<Uri>, persistable: Boolean) {
        scope.launch {
            val added = try { FileShelfStore.add(this@FileShelfImportActivity, uris, persistable) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { 0 }
            Toast.makeText(this@FileShelfImportActivity,
                getString(R.string.file_shelf_import_result, added, uris.size), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        private const val PICK = 1
        @Suppress("DEPRECATION")
        private fun incomingUris(intent: Intent): List<Uri> = buildList {
            intent.data?.let(::add)
            intent.clipData?.let { clip ->
                repeat(minOf(clip.itemCount, FileShelfPolicy.MAX_ITEMS)) { i -> clip.getItemAt(i).uri?.let(::add) }
            }
            runCatching {
                if (intent.action == Intent.ACTION_SEND_MULTIPLE)
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.take(FileShelfPolicy.MAX_ITEMS)?.forEach(::add)
                else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let(::add)
            }
        }.filter { it.scheme == "content" }.distinct().take(FileShelfPolicy.MAX_ITEMS)
    }
}
