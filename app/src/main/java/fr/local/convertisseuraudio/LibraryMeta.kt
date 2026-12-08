package fr.local.convertisseuraudio

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

internal class LibraryMeta(context: Context) : SQLiteOpenHelper(context.applicationContext, "library.db", null, 2) {
    private val appContext = context.applicationContext

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE records (id INTEGER PRIMARY KEY, source TEXT UNIQUE NOT NULL, note TEXT NOT NULL DEFAULT '', favorite INTEGER NOT NULL DEFAULT 0, folder TEXT NOT NULL DEFAULT '')")
        createTranscriptsTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createTranscriptsTable(db)
        }
    }

    private fun createTranscriptsTable(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS transcripts (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "source TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, " +
                "engine TEXT NOT NULL, " +
                "language TEXT NOT NULL, " +
                "label TEXT NOT NULL DEFAULT '', " +
                "segments_json TEXT NOT NULL, " +
                "full_text TEXT NOT NULL, " +
                "is_active INTEGER NOT NULL DEFAULT 1)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_transcripts_source ON transcripts(source)")
    }

    data class Entry(val note: String = "", val favorite: Boolean = false, val folder: String = "")

    fun get(key: String): Entry = readableDatabase.query(
        "records", arrayOf("note", "favorite", "folder"), "source=?", arrayOf(key), null, null, null
    ).use { if (it.moveToFirst()) Entry(it.getString(0), it.getInt(1) != 0, it.getString(2)) else Entry() }

    fun put(key: String, entry: Entry) {
        val db = writableDatabase
        db.insertWithOnConflict("records", null, ContentValues().apply { put("source", key) }, SQLiteDatabase.CONFLICT_IGNORE)
        db.update(
            "records",
            ContentValues().apply {
                put("note", entry.note)
                put("favorite", if (entry.favorite) 1 else 0)
                put("folder", entry.folder)
            },
            "source=?",
            arrayOf(key)
        )
        DurableMetadata.scheduleSnapshot(appContext)
    }

    fun updateNote(key: String, note: String) {
        val db = writableDatabase
        db.insertWithOnConflict("records", null, ContentValues().apply { put("source", key) }, SQLiteDatabase.CONFLICT_IGNORE)
        db.update("records", ContentValues().apply { put("note", note) }, "source=?", arrayOf(key))
        DurableMetadata.scheduleSnapshot(appContext)
    }

    fun move(old: String, new: String) {
        if (old == new) return
        val db = writableDatabase
        db.update("records", ContentValues().apply { put("source", new) }, "source=?", arrayOf(old))
        db.update("transcripts", ContentValues().apply { put("source", new) }, "source=?", arrayOf(old))
        DurableMetadata.scheduleSnapshot(appContext)
    }

    fun folders(): List<String> = readableDatabase.rawQuery(
        "SELECT DISTINCT folder FROM records WHERE folder <> '' ORDER BY folder", null
    ).use { c -> mutableListOf<String>().apply { while (c.moveToNext()) add(c.getString(0)) } }

    fun remove(key: String) {
        val db = writableDatabase
        db.delete("records", "source=?", arrayOf(key))
        db.delete("transcripts", "source=?", arrayOf(key))
        DurableMetadata.scheduleSnapshot(appContext)
    }

    fun listTranscripts(key: String): List<TranscriptVersion> {
        val items = mutableListOf<TranscriptVersion>()
        readableDatabase.query(
            "transcripts",
            arrayOf("id", "source", "created_at", "engine", "language", "label", "segments_json", "full_text", "is_active"),
            "source=?",
            arrayOf(key),
            null,
            null,
            "created_at DESC, id DESC"
        ).use { c ->
            while (c.moveToNext()) {
                items.add(
                    TranscriptVersion(
                        id = c.getLong(0),
                        sourceKey = c.getString(1),
                        createdAt = c.getLong(2),
                        engine = c.getString(3),
                        language = c.getString(4),
                        label = c.getString(5),
                        segments = TranscriptionFormats.segmentsFromJson(c.getString(6)),
                        fullText = c.getString(7),
                        isActive = c.getInt(8) != 0
                    )
                )
            }
        }
        return items
    }

    fun activeTranscript(key: String): TranscriptVersion? {
        val all = listTranscripts(key)
        return all.firstOrNull { it.isActive } ?: all.firstOrNull()
    }

    fun addTranscript(
        key: String,
        engine: String,
        language: String,
        segments: List<TranscriptSegment>,
        label: String = "",
        createdAt: Long = System.currentTimeMillis(),
        makeActive: Boolean = true,
        scheduleBackup: Boolean = true
    ): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (makeActive) {
                db.update("transcripts", ContentValues().apply { put("is_active", 0) }, "source=?", arrayOf(key))
            }
            val fullText = TranscriptionFormats.buildPlainText(segments)
            val id = db.insert(
                "transcripts",
                null,
                ContentValues().apply {
                    put("source", key)
                    put("created_at", createdAt)
                    put("engine", engine)
                    put("language", language)
                    put("label", label)
                    put("segments_json", TranscriptionFormats.segmentsToJson(segments))
                    put("full_text", fullText)
                    put("is_active", if (makeActive) 1 else 0)
                }
            )
            db.setTransactionSuccessful()
            if (scheduleBackup) DurableMetadata.scheduleSnapshot(appContext)
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun setActiveTranscript(key: String, transcriptId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update("transcripts", ContentValues().apply { put("is_active", 0) }, "source=?", arrayOf(key))
            db.update("transcripts", ContentValues().apply { put("is_active", 1) }, "id=? AND source=?", arrayOf(transcriptId.toString(), key))
            db.setTransactionSuccessful()
            DurableMetadata.scheduleSnapshot(appContext)
        } finally {
            db.endTransaction()
        }
    }

    fun deleteTranscript(transcriptId: Long) {
        writableDatabase.delete("transcripts", "id=?", arrayOf(transcriptId.toString()))
        DurableMetadata.scheduleSnapshot(appContext)
    }

    fun hasTranscript(key: String): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM transcripts WHERE source=? LIMIT 1", arrayOf(key)
    ).use { it.moveToFirst() }
}
