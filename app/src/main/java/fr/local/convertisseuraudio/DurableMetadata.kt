package fr.local.convertisseuraudio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import java.io.File

/**
 * Maintains an atomic private JSON snapshot of metadata & transcripts and optional alternating
 * external JSON snapshots in a user-selected SAF folder.
 */
internal object DurableMetadata {
    private val handler = Handler(Looper.getMainLooper())
    private var pendingRunnable: Runnable? = null

    private fun snapshotFile(context: Context): File = File(context.filesDir, "library-snapshot.json")

    fun scheduleSnapshot(context: Context) {
        val app = context.applicationContext
        pendingRunnable?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            Thread({
                runCatching { writeSnapshotNow(app) }
            }, "meta-snapshot").start()
        }
        pendingRunnable = task
        handler.postDelayed(task, 1200L)
    }

    fun writeSnapshotNow(context: Context) {
        val json = MetadataBackup.export(context)
        val dest = snapshotFile(context)
        val tmp = File(context.filesDir, "library-snapshot.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(dest)) {
            dest.writeText(json)
            tmp.delete()
        }

        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val treeStr = prefs.getString("durable_backup_tree", null) ?: return
        val treeUri = runCatching { Uri.parse(treeStr) }.getOrNull() ?: return
        val slot = if (prefs.getInt("durable_backup_slot", 0) == 0) 1 else 0
        val fileName = if (slot == 0) "convertisseur-backup-a.json" else "convertisseur-backup-b.json"
        if (writeTreeFile(context, treeUri, fileName, json)) {
            prefs.edit().putInt("durable_backup_slot", slot).apply()
        }
    }

    fun restoreIfNeeded(context: Context) {
        val dbFile = context.getDatabasePath("library.db")
        if (dbFile.exists()) return
        val local = snapshotFile(context)
        if (local.exists()) {
            runCatching { MetadataBackup.restore(context, local.readText()) }
            return
        }
        val treeStr = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("durable_backup_tree", null) ?: return
        val treeUri = runCatching { Uri.parse(treeStr) }.getOrNull() ?: return
        restoreFromTree(context, treeUri)
    }

    fun restoreFromTree(context: Context, treeUri: Uri): Boolean {
        val json = readLatestTreeFile(context, treeUri) ?: return false
        return runCatching {
            MetadataBackup.restore(context, json)
            true
        }.getOrDefault(false)
    }

    private fun writeTreeFile(context: Context, treeUri: Uri, name: String, content: String): Boolean {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val existing = findChild(context, treeUri, docId, name)
            val target = existing ?: DocumentsContract.createDocument(
                context.contentResolver, parent, "application/json", name
            ) ?: return false
            context.contentResolver.openOutputStream(target, "wt")?.bufferedWriter()?.use {
                it.write(content)
            } ?: return false
            true
        }.getOrDefault(false)
    }

    private fun readLatestTreeFile(context: Context, treeUri: Uri): String? {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val candidates = listOf("convertisseur-backup-a.json", "convertisseur-backup-b.json")
                .mapNotNull { findChildWithTime(context, treeUri, docId, it) }
                .sortedByDescending { it.second }
            val best = candidates.firstOrNull()?.first ?: return null
            context.contentResolver.openInputStream(best)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
    }

    private fun findChild(context: Context, treeUri: Uri, parentDocId: String, name: String): Uri? {
        return findChildWithTime(context, treeUri, parentDocId, name)?.first
    }

    private fun findChildWithTime(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        name: String
    ): Pair<Uri, Long>? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            ),
            null,
            null,
            null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                    return uri to c.getLong(2)
                }
            }
        }
        return null
    }
}
