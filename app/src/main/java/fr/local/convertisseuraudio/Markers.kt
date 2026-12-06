package fr.local.convertisseuraudio

import android.content.Context
internal object Markers {
    private fun prefs(c:Context)=c.getSharedPreferences("settings",Context.MODE_PRIVATE)
    fun read(c:Context,key:String):List<Int> = prefs(c).getString("markers:$key", "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.distinct().sorted()
    fun write(c:Context,key:String,marks:List<Int>) { prefs(c).edit().putString("markers:$key",marks.distinct().sorted().joinToString(",")).apply(); DurableMetadata.changed(c) }
    fun name(c:Context,key:String,ms:Int,default:String):String = prefs(c).getString("marker-name:$key:$ms",default) ?: default
    fun rename(c:Context,key:String,ms:Int,name:String) { prefs(c).edit().putString("marker-name:$key:$ms",name).apply(); DurableMetadata.changed(c) }
    fun remove(c:Context,key:String,ms:Int) { write(c,key,read(c,key)-ms); prefs(c).edit().remove("marker-name:$key:$ms").apply(); DurableMetadata.changed(c) }
    fun copyEdited(c:Context,old:String,new:String,range:LongRange?,remove:Boolean) {
        val mapped=read(c,old).mapNotNull { ms ->
            val t=ms.toLong()
            val target=when {
                range==null -> t
                !remove && t>=range.first && t<range.last -> t-range.first
                remove && t<range.first -> t
                remove && t>=range.last -> t-(range.last-range.first)
                else -> null
            }
            target?.let { ms to it.toInt() }
        }
        write(c,new,mapped.map { it.second })
        mapped.forEach { (oldMs,newMs) -> prefs(c).getString("marker-name:$old:$oldMs",null)?.let { rename(c,new,newMs,it) } }
    }
    fun move(c:Context,old:String,new:String) {
        if(old==new) return
        val p=prefs(c); val e=p.edit(); val marks=read(c,old)
        e.putString("markers:$new",marks.joinToString(",")).remove("markers:$old")
        for(ms in marks) { val a="marker-name:$old:$ms"; p.getString(a,null)?.let { e.putString("marker-name:$new:$ms",it) }; e.remove(a) }
        if(p.contains("position:$old")) e.putInt("position:$new",p.getInt("position:$old",0)).remove("position:$old")
        e.apply(); DurableMetadata.changed(c)
    }
}
