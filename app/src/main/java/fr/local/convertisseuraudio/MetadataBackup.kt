package fr.local.convertisseuraudio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Backup only metadata, not audio. Match files by exact name and byte count. */
internal object MetadataBackup {
    fun export(context: Context): String {
        val records = JSONArray()
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        LibraryMeta(context).use { db ->
            (AudioStorage.list(context) + AudioStorage.list(context, true)).forEach { file ->
                val meta = db.get(file.key)
                val markers = JSONArray()
                Markers.read(context, file.key).forEach { ms ->
                    markers.put(
                        JSONObject()
                            .put("ms", ms)
                            .put("name", Markers.name(context, file.key, ms, ""))
                    )
                }
                records.put(
                    JSONObject()
                        .put("source", file.key)
                        .put("name", file.name)
                        .put("size", file.size)
                        .put("note", meta.note)
                        .put("favorite", meta.favorite)
                        .put("folder", meta.folder)
                        .put("position", prefs.getInt("position:${file.key}", 0))
                        .put("markers", markers)
                        .apply { db.transcript(file)?.let { put("transcript", it.json()) } }
                )
            }
        }
        return JSONObject().put("version", 2).put("records", records).toString(2)
    }

    fun restore(context: Context, json: String) {
        val root = JSONObject(json)
        require(root.getInt("version") in 1..2)
        val records = root.getJSONArray("records")
        val files = (AudioStorage.list(context) + AudioStorage.list(context, true)).groupBy { it.name to it.size }
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        LibraryMeta(context).use { db ->
            for (i in 0 until records.length()) {
                val entry = records.getJSONObject(i)
                val file = files[entry.getString("name") to entry.getLong("size")]?.singleOrNull() ?: continue
                db.put(
                    file.key,
                    LibraryMeta.Entry(
                        entry.optString("note"),
                        entry.optBoolean("favorite"),
                        entry.optString("folder")
                    )
                )
                entry.optJSONObject("transcript")?.let { db.saveTranscript(file, Transcript.parse(it)) }
                val marks = entry.getJSONArray("markers")
                val ms = (0 until marks.length()).map { marks.getJSONObject(it).getInt("ms") }.filter { it >= 0 }
                Markers.write(context, file.key, ms)
                for (j in 0 until marks.length()) {
                    val mark = marks.getJSONObject(j)
                    if (mark.getInt("ms") >= 0) Markers.rename(context, file.key, mark.getInt("ms"), mark.optString("name"))
                }
                prefs.edit().putInt("position:${file.key}", entry.optInt("position").coerceAtLeast(0)).apply()
            }
        }
    }
}
