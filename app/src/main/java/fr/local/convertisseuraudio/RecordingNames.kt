package fr.local.convertisseuraudio

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object RecordingNames {
    fun timestamp(now: Date = Date()): String = SimpleDateFormat("dd-MM-yy_HH'h'mm", Locale.FRANCE).format(now)
    fun valid(name: String): Boolean = name.isNotBlank() && name != "." && name != ".." && name.length <= 120 && name.none { it == '/' || it == '\\' || it.isISOControl() }
    fun occupied(context: Context): Set<String> = (AudioStorage.list(context) + AudioStorage.list(context,true)).map { it.name.lowercase(Locale.ROOT) }.toSet()
    fun next(base: String, used: Set<String>, numbered: Boolean = false): String {
        var i = if(numbered) 1 else 0
        while(true) {
            val candidate = if(i==0) base else "${base}_$i"
            if("$candidate.m4a".lowercase(Locale.ROOT) !in used) return candidate
            i=if(i==0 && (base.endsWith("_monté") || base.endsWith("_traité"))) 2 else i+1
        }
    }
    fun fresh(context: Context): String = next(timestamp(),occupied(context))
    fun copyBase(title: String): String {
        val clean = title.replace(Regex(" - (traité|montage) [0-9a-f]{6}$"), "")
        val legacy=Regex("^(\\d{4})-(\\d{2})-(\\d{2})_(\\d{2})-(\\d{2})(?:-\\d{2}(?:-\\d{3})?)?$").matchEntire(clean)
        return if(legacy != null) { val g=legacy.groupValues; "${g[3]}-${g[2]}-${g[1].takeLast(2)}_${g[4]}h${g[5]}" } else clean.replace(Regex("(?:_(?:monté|traité|montage)(?:_\\d+)?|_\\d+)$"), "").replace(Regex("^(\\d{2}-\\d{2}-)20(\\d{2}_)") , "$1$2").take(105)
    }
    fun copySuggestion(context: Context,title: String, suffix:String): String = next(copyBase(title)+(if(suffix=="montage") "_monté" else "_traité"),occupied(context))
}
