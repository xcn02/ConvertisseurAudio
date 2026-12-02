package fr.local.convertisseuraudio

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as Docs
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import org.json.JSONObject
import org.json.JSONArray
import android.os.Build
import android.content.pm.PackageManager

/** Optional shared-folder backup: two alternating complete snapshots. No audio is copied. */
internal object DurableMetadata {
    private val worker=Executors.newSingleThreadScheduledExecutor()
    private var pending:ScheduledFuture<*>?=null
    @Volatile private var restoring=false
    private fun prefs(c:Context)=c.getSharedPreferences("settings",Context.MODE_PRIVATE)
    fun tree(c:Context)=prefs(c).getString("metadata_tree",null)?.let(Uri::parse)
    fun enabled(c:Context)=tree(c)!=null
    private fun canRead(c:Context):Boolean=Build.VERSION.SDK_INT<29 || c.checkSelfPermission(if(Build.VERSION.SDK_INT>=33)android.Manifest.permission.READ_MEDIA_AUDIO else android.Manifest.permission.READ_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED
    private fun identity(o:JSONObject)="${o.optString("name")}:${o.optLong("size")}"
    @Synchronized fun forget(c:Context,file:AudioStorage.Recording) {
        if(!enabled(c))return
        val set=prefs(c).getStringSet("metadata_deleted",emptySet()).orEmpty().toMutableSet();set.add("${file.name}:${file.size}");prefs(c).edit().putStringSet("metadata_deleted",set).apply()
    }
    private val names=listOf("Convertisseur-metadata-A.json","Convertisseur-metadata-B.json")
    private fun children(c:Context,tree:Uri):Map<String,Uri> {
        val id=Docs.getTreeDocumentId(tree); val result=mutableMapOf<String,Uri>()
        c.contentResolver.query(Docs.buildChildDocumentsUriUsingTree(tree,id),arrayOf(Docs.Document.COLUMN_DOCUMENT_ID,Docs.Document.COLUMN_DISPLAY_NAME),null,null,null)?.use { cur -> while(cur.moveToNext()) { val n=cur.getString(1); if(n in names) result[n]=Docs.buildDocumentUriUsingTree(tree,cur.getString(0)) } } ?: error("Dossier inaccessible")
        return result
    }
    private fun snapshots(c:Context,tree:Uri):List<Pair<String,JSONObject>> = children(c,tree).mapNotNull { (name,uri) -> runCatching { c.contentResolver.openInputStream(uri)!!.bufferedReader().use { JSONObject(it.readText()) } }.getOrNull()?.takeIf { it.optInt("version") in 1..2 && it.optJSONArray("records")!=null }?.let { name to it } }.sortedByDescending { it.second.optLong("savedAt") }
    private fun restore(c:Context,tree:Uri):Boolean { check(canRead(c)) { "Autorise d’abord l’accès aux audios existants" }; val latest=snapshots(c,tree).firstOrNull() ?: return false; restoring=true;try { MetadataBackup.restore(c,latest.second.toString()); return true } finally { restoring=false } }
    private fun save(c:Context,tree:Uri) {
        check(canRead(c)) { "Accès aux audios non autorisé" }; val current=children(c,tree); val last=snapshots(c,tree).firstOrNull()
        val name=names.first { it!=last?.first }; val doc=current[name] ?: Docs.createDocument(c.contentResolver,Docs.buildDocumentUriUsingTree(tree,Docs.getTreeDocumentId(tree)),"application/json",name) ?: error("Création impossible")
        val fresh=JSONObject(MetadataBackup.export(c));val entries=fresh.getJSONArray("records")
        val keys=(0 until entries.length()).map { identity(entries.getJSONObject(it)) }.toSet()
        val sources=(0 until entries.length()).map { entries.getJSONObject(it).optString("source") }.filter { it.isNotEmpty() }.toSet()
        val tombstones=prefs(c).getStringSet("metadata_deleted",emptySet()).orEmpty().toSet()
        // Keep metadata for currently inaccessible/unindexed audio. Explicit app deletions are not carried forward.
        last?.second?.optJSONArray("records")?.let { old -> for(i in 0 until old.length()){ val item=old.getJSONObject(i); if(identity(item) !in keys && identity(item) !in tombstones && item.optString("source") !in sources)entries.put(item) } }
        val content=fresh.put("savedAt",System.currentTimeMillis()).toString()
        requireNotNull(c.contentResolver.openOutputStream(doc,"wt")).bufferedWriter().use { it.write(content) }
        // Verify read-back before the next snapshot can replace the other slot.
        check(requireNotNull(c.contentResolver.openInputStream(doc)).bufferedReader().use { it.readText() }==content) { "Sauvegarde incomplète" }
        synchronized(this) { val remaining=prefs(c).getStringSet("metadata_deleted",emptySet()).orEmpty().toSet()-tombstones; prefs(c).edit().putStringSet("metadata_deleted",remaining).apply() }
    }
    fun connect(c:Context,tree:Uri,callback:(Result<Boolean>)->Unit) { val app=c.applicationContext; worker.execute {
        val r=runCatching { val restored=restore(app,tree); prefs(app).edit().putString("metadata_tree",tree.toString()).apply(); save(app,tree); restored }; callback(r)
    } }
    fun recoverIfMissing(c:Context,callback:()->Unit) {
        val app=c.applicationContext; val tree=tree(app) ?: return
        if(app.getDatabasePath("library.db").exists() || !canRead(app)) return
        worker.execute { runCatching { restore(app,tree) }.onFailure { android.util.Log.w("Metadata","Restauration impossible",it) }; callback() }
    }
    @Synchronized fun changed(c:Context) {
        val app=c.applicationContext; val tree=tree(app) ?: return
        if(restoring || !canRead(app))return
        pending?.cancel(false); pending=worker.schedule({ runCatching { save(app,tree) }.onFailure { android.util.Log.w("Metadata","Sauvegarde impossible",it) } },1200,TimeUnit.MILLISECONDS)
    }
}
