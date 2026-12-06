package fr.local.convertisseuraudio

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract as Docs
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Automatic private metadata snapshot plus optional shared-folder mirror. No audio is copied. */
internal object DurableMetadata {
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "metadata-backup")
    }
    private var pending: ScheduledFuture<*>? = null
    @Volatile
    private var restoring = false

    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun tree(c: Context): Uri? = prefs(c).getString("metadata_tree", null)?.let(Uri::parse)
    fun enabled(c: Context): Boolean = tree(c) != null

    private fun canRead(c: Context): Boolean =
        Build.VERSION.SDK_INT < 29 || c.checkSelfPermission(
            if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_AUDIO
            else android.Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

    private fun identity(o: JSONObject) = "${o.optString("name")}:${o.optLong("size")}"

    @Synchronized
    fun forget(c: Context, file: AudioStorage.Recording) {
        val set = prefs(c).getStringSet("metadata_deleted", emptySet()).orEmpty().toMutableSet()
        set.add("${file.name}:${file.size}")
        prefs(c).edit().putStringSet("metadata_deleted", set).apply()
    }

    private val names = listOf("Convertisseur-metadata-A.json", "Convertisseur-metadata-B.json")

    private fun children(c: Context, tree: Uri): Map<String, Uri> {
        val id = Docs.getTreeDocumentId(tree)
        val result = mutableMapOf<String, Uri>()
        c.contentResolver.query(
            Docs.buildChildDocumentsUriUsingTree(tree, id),
            arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cur ->
            while (cur.moveToNext()) {
                val n = cur.getString(1)
                if (n in names) result[n] = Docs.buildDocumentUriUsingTree(tree, cur.getString(0))
            }
        } ?: error("Dossier inaccessible")
        return result
    }

    private fun snapshots(c: Context, tree: Uri): List<Pair<String, JSONObject>> =
        children(c, tree).mapNotNull { (name, uri) ->
            runCatching {
                c.contentResolver.openInputStream(uri)!!.bufferedReader().use { JSONObject(it.readText()) }
            }.getOrNull()?.takeIf {
                it.optInt("version") in 1..2 && it.optJSONArray("records") != null
            }?.let { name to it }
        }.sortedByDescending { it.second.optLong("savedAt") }

    private fun restore(c: Context, tree: Uri): Boolean {
        check(canRead(c)) { "Autorise d’abord l’accès aux audios existants" }
        val latest = snapshots(c, tree).firstOrNull() ?: return false
        restoring = true
        try {
            MetadataBackup.restore(c, latest.second.toString())
            return true
        } finally {
            restoring = false
        }
    }

    private fun privateFile(c: Context) = AtomicFile(File(c.filesDir, "library-metadata-v2.json"))

    private fun privateSnapshot(c: Context): JSONObject? =
        runCatching {
            privateFile(c).openRead().bufferedReader().use { JSONObject(it.readText()) }
        }.getOrNull()?.takeIf { it.optJSONArray("records") != null }

    private fun merge(c: Context, older: List<JSONObject>): JSONObject {
        val fresh = JSONObject(MetadataBackup.export(c))
        val entries = fresh.getJSONArray("records")
        val keys = (0 until entries.length()).map { identity(entries.getJSONObject(it)) }.toMutableSet()
        val sources = (0 until entries.length())
            .map { entries.getJSONObject(it).optString("source") }
            .filter { it.isNotEmpty() }
            .toMutableSet()
        val tombstones = prefs(c).getStringSet("metadata_deleted", emptySet()).orEmpty()
        for (snapshot in older.sortedByDescending { it.optLong("savedAt") }) {
            val old = snapshot.optJSONArray("records") ?: continue
            for (i in 0 until old.length()) {
                val item = old.getJSONObject(i)
                val id = identity(item)
                val source = item.optString("source")
                if (id !in keys && id !in tombstones && source !in sources) {
                    entries.put(item)
                    keys.add(id)
                    if (source.isNotEmpty()) sources.add(source)
                }
            }
        }
        return fresh.put("savedAt", System.currentTimeMillis())
    }

    private fun savePrivate(c: Context, content: String) {
        val atomic = privateFile(c)
        val out = atomic.startWrite()
        try {
            out.write(content.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
        } catch (t: Throwable) {
            atomic.failWrite(out)
            throw t
        }
    }

    private fun save(c: Context, tree: Uri?) {
        val oldPrivate = privateSnapshot(c)
        val shared = if (tree != null && canRead(c)) runCatching { snapshots(c, tree) } else null
        val last = shared?.getOrNull()?.firstOrNull()
        val tombstones = prefs(c).getStringSet("metadata_deleted", emptySet()).orEmpty().toSet()
        val content = merge(c, listOfNotNull(oldPrivate, last?.second)).toString()
        savePrivate(c, content)
        if (tree != null) {
            check(canRead(c)) { "Accès aux audios non autorisé" }
            shared?.getOrThrow()
            val current = children(c, tree)
            val name = names.first { it != last?.first }
            val doc = current[name] ?: Docs.createDocument(
                c.contentResolver,
                Docs.buildDocumentUriUsingTree(tree, Docs.getTreeDocumentId(tree)),
                "application/json",
                name
            ) ?: error("Création impossible")
            requireNotNull(c.contentResolver.openOutputStream(doc, "wt")).bufferedWriter().use { it.write(content) }
            check(requireNotNull(c.contentResolver.openInputStream(doc)).bufferedReader().use { it.readText() } == content) {
                "Sauvegarde incomplète"
            }
        }
        synchronized(this) {
            val remaining = prefs(c).getStringSet("metadata_deleted", emptySet()).orEmpty().toSet() - tombstones
            prefs(c).edit().putStringSet("metadata_deleted", remaining).apply()
        }
    }

    fun connect(c: Context, tree: Uri, callback: (Result<Boolean>) -> Unit) {
        val app = c.applicationContext
        worker.execute {
            val r = runCatching {
                val restored = restore(app, tree)
                prefs(app).edit().putString("metadata_tree", tree.toString()).apply()
                save(app, tree)
                restored
            }
            callback(r)
        }
    }

    fun recoverIfMissing(c: Context, callback: () -> Unit) {
        val app = c.applicationContext
        if (app.getDatabasePath("library.db").exists()) return
        val tree = tree(app)
        if (!File(app.filesDir, "library-metadata-v2.json").exists() && tree == null) return
        restoring = true
        worker.execute {
            try {
                val candidates = listOfNotNull(
                    privateSnapshot(app),
                    tree?.takeIf { canRead(app) }?.let { runCatching { snapshots(app, it).firstOrNull()?.second }.getOrNull() }
                )
                candidates.maxByOrNull { it.optLong("savedAt") }?.let { MetadataBackup.restore(app, it.toString()) }
            } catch (e: Exception) {
                android.util.Log.w("Metadata", "Restauration impossible", e)
            } finally {
                restoring = false
                callback()
            }
        }
    }

    @Synchronized
    fun changed(c: Context) {
        val app = c.applicationContext
        if (restoring) return
        pending?.cancel(false)
        pending = worker.schedule({
            runCatching { save(app, tree(app)) }
                .onFailure { android.util.Log.w("Metadata", "Sauvegarde impossible", it) }
        }, 1200, TimeUnit.MILLISECONDS)
    }
}
