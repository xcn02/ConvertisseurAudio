package fr.local.convertisseuraudio

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

internal class LibraryMeta(context: Context): SQLiteOpenHelper(context.applicationContext,"library.db",null,1) {
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE records (id INTEGER PRIMARY KEY, source TEXT UNIQUE NOT NULL, note TEXT NOT NULL DEFAULT '', favorite INTEGER NOT NULL DEFAULT 0, folder TEXT NOT NULL DEFAULT '')")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) = Unit
    data class Entry(val note:String="",val favorite:Boolean=false,val folder:String="")
    fun get(key:String):Entry = readableDatabase.query("records",arrayOf("note","favorite","folder"),"source=?",arrayOf(key),null,null,null).use { if(it.moveToFirst()) Entry(it.getString(0),it.getInt(1)!=0,it.getString(2)) else Entry() }
    fun put(key:String,entry:Entry) {
        val db=writableDatabase
        db.insertWithOnConflict("records",null,ContentValues().apply { put("source",key) },SQLiteDatabase.CONFLICT_IGNORE)
        db.update("records",ContentValues().apply { put("note",entry.note); put("favorite",if(entry.favorite) 1 else 0); put("folder",entry.folder) },"source=?",arrayOf(key))
    }
    fun updateNote(key:String,note:String) {
        val db=writableDatabase
        db.insertWithOnConflict("records",null,ContentValues().apply { put("source",key) },SQLiteDatabase.CONFLICT_IGNORE)
        db.update("records",ContentValues().apply { put("note",note) },"source=?",arrayOf(key))
    }
    fun move(old:String,new:String) { if(old!=new) writableDatabase.update("records",ContentValues().apply { put("source",new) },"source=?",arrayOf(old)) }
    fun folders():List<String> = readableDatabase.rawQuery("SELECT DISTINCT folder FROM records WHERE folder <> '' ORDER BY folder",null).use { c -> mutableListOf<String>().apply { while(c.moveToNext()) add(c.getString(0)) } }
    fun remove(key:String) { writableDatabase.delete("records","source=?",arrayOf(key)) }
}
