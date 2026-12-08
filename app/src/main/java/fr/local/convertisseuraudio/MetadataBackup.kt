package fr.local.convertisseuraudio

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray

/** Backup only metadata and transcripts, not audio or API keys. Match files by exact name and byte count. */
internal object MetadataBackup {
    fun export(context: Context): String {
        val records = JSONArray()
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        LibraryMeta(context).use { db ->
            (AudioStorage.list(context) + AudioStorage.list(context, true)).forEach { file ->
                val meta = db.get(file.key)
                val markers = JSONArray()
                Markers.read(context, file.key).forEach { ms ->
                    markers.put(JSONObject().put("ms", ms).put("name", Markers.name(context, file.key, ms, "")))
                }
                val transcripts = JSONArray()
                db.listTranscripts(file.key).forEach { tv ->
                    transcripts.put(
                        JSONObject()
                            .put("createdAt", tv.createdAt)
                            .put("engine", tv.engine)
                            .put("language", tv.language)
                            .put("label", tv.label)
                            .put("active", tv.isActive)
                            .put("segments", JSONArray(TranscriptionFormats.segmentsToJson(tv.segments)))
                    )
                }
                records.put(
                    JSONObject()
                        .put("name", file.name)
                        .put("size", file.size)
                        .put("note", meta.note)
                        .put("favorite", meta.favorite)
                        .put("folder", meta.folder)
                        .put("position", prefs.getInt("position:${file.key}", 0))
                        .put("markers", markers)
                        .put("transcripts", transcripts)
                )
            }
        }
        return JSONObject().put("version", 2).put("records", records).toString(2)
    }

    fun restore(context: Context, json: String) {
        val root = JSONObject(json)
        val version = root.getInt("version")
        require(version == 1 || version == 2)
        val records = root.getJSONArray("records")
        val files = (AudioStorage.list(context) + AudioStorage.list(context, true)).groupBy { it.name to it.size }
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        LibraryMeta(context).use { db ->
            for (i in 0 until records.length()) {
                val entry = records.getJSONObject(i)
                val file = files[entry.getString("name") to entry.getLong("size")]?.singleOrNull() ?: continue
                db.put(file.key, LibraryMeta.Entry(entry.optString("note"), entry.optBoolean("favorite"), entry.optString("folder")))
                val marks = entry.optJSONArray("markers")
                if (marks != null) {
                    val ms = (0 until marks.length()).map { marks.getJSONObject(it).getInt("ms") }.filter { it >= 0 }
                    Markers.write(context, file.key, ms)
                    for (j in 0 until marks.length()) {
                        val mark = marks.getJSONObject(j)
                        if (mark.getInt("ms") >= 0) Markers.rename(context, file.key, mark.getInt("ms"), mark.optString("name"))
                    }
                }
                prefs.edit().putInt("position:${file.key}", entry.optInt("position").coerceAtLeast(0)).apply()
                val transcripts = entry.optJSONArray("transcripts")
                if (transcripts != null && transcripts.length() > 0 && !db.hasTranscript(file.key)) {
                    for (t in transcripts.length() - 1 downTo 0) {
                        val tv = transcripts.getJSONObject(t)
                        val segs = TranscriptionFormats.segmentsFromJson(tv.optJSONArray("segments")?.toString().orEmpty())
                        db.addTranscript(
                            key = file.key,
                            engine = tv.optString("engine", "restored"),
                            language = tv.optString("language", "fr"),
                            segments = segs,
                            label = tv.optString("label", ""),
                            createdAt = tv.optLong("createdAt", System.currentTimeMillis()),
                            makeActive = tv.optBoolean("active", t == 0),
                            scheduleBackup = false
                        )
                    }
                }
            }
        }
    }
}
