package fr.local.convertisseuraudio

import android.content.Context
import android.media.*
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.*
import org.json.JSONArray
import org.json.JSONObject

internal object WhisperNative {
    init { System.loadLibrary("voice_whisper") }
    external fun open(path:String):Long
    external fun close(ptr:Long)
    external fun run(ptr:Long,samples:FloatArray,language:String,prompt:String,vadPath:String,threads:Int,cb:WhisperCallbacks):Int
    external fun language(id:Int):String
}
internal class WhisperCallbacks(private val stop:AtomicBoolean,private val update:(Int)->Unit,private val add:(Long,Long,String,Boolean)->Unit) {
    fun cancelled()=stop.get()
    fun progress(p:Int)=update(p)
    fun segment(a:Long,b:Long,text:ByteArray,uncertain:Boolean)=add(a,b,text.toString(Charsets.UTF_8),uncertain)
}
internal data class TranscriptSegment(val start:Long,val end:Long,val text:String,val uncertain:Boolean=false)
internal data class Transcript(val model:String,val language:String,val segments:List<TranscriptSegment>,val history:List<Transcript> = emptyList()) {
    fun json():JSONObject=JSONObject().put("model",model).put("language",language).put("segments",JSONArray().apply { segments.forEach { put(JSONObject().put("start",it.start).put("end",it.end).put("text",it.text).put("uncertain",it.uncertain)) } }).apply { if(history.isNotEmpty())put("history",JSONArray().apply{history.forEach{put(it.copy(history=emptyList()).json())}}) }
    fun export(type:String):String=when(type) {
        "srt","vtt" -> (if(type=="vtt") "WEBVTT\n\n" else "")+segments.mapIndexed { i,s -> (if(type=="srt") "${i+1}\n" else "")+"${stamp(s.start,type=="srt")} --> ${stamp(s.end,type=="srt")}\n${s.text}\n" }.joinToString("\n")
        else -> segments.joinToString("\n") { "[${stamp(it.start,false)}] ${it.text}" }
    }
    companion object {
        fun stamp(ms:Long,comma:Boolean=false):String=String.format(java.util.Locale.ROOT,"%02d:%02d:%02d%s%03d",ms/3600000,ms/60000%60,ms/1000%60,if(comma) "," else ".",ms%1000)
        fun parse(j:JSONObject):Transcript { val a=j.getJSONArray("segments"); return Transcript(j.getString("model"),j.getString("language"),(0 until a.length()).map { i -> a.getJSONObject(i).let { TranscriptSegment(it.getLong("start"),it.getLong("end"),it.getString("text"),it.optBoolean("uncertain")) } }.filter { it.start>=0 && it.end>it.start }.sortedBy { it.start },j.optJSONArray("history")?.let{h->(0 until h.length()).mapNotNull{ i->runCatching{parse(h.getJSONObject(i)).copy(history=emptyList())}.getOrNull()}} ?: emptyList()) }
    }
}
/** Decode sequentially; bounded PCM memory. Downmix then integrate samples into 16 kHz bins (anti-aliasing box filter). */
internal object WhisperTranscriber {
    fun transcribe(c:Context,file:AudioStorage.Recording,model:WhisperModels.Model,language:String,stop:AtomicBoolean,progress:(Int)->Unit):Transcript {
        val ptr=WhisperNative.open(WhisperModels.file(c,model).path); check(ptr!=0L) { "Modèle Whisper illisible" }
        val result=ArrayList<TranscriptSegment>(); var lang=language; var offset=0L; var used=0; val pcm=FloatArray(16000*30); var duration=0L
        fun checkStop(){ if(stop.get()) throw InterruptedException("Annulé") }
        fun process(n:Int) {
            if(n<=0) return; checkStop()
            val from=offset*1000/16000; val end=(offset+n)*1000/16000
            val samples=pcm.copyOf(n); val energy=samples.sumOf { (it*it).toDouble() }/n
            // Skip only digital or near-digital silence; quiet speech otherwise goes through Whisper.
            if(energy>1e-9) {
                val prompt=""
                val cb=WhisperCallbacks(stop,{ p -> if(duration>0) progress(((from+(end-from)*p/100)*100/duration).toInt().coerceIn(0,99)) },{ a,b,t,uncertain ->
                    val start=(from+a).coerceIn(from,end); val finish=(from+b).coerceIn(start,end); val text=t.trim()
                    if(text.isNotEmpty() && finish>start) result.add(TranscriptSegment(start,finish,text,uncertain))
                })
                val rc=WhisperNative.run(ptr,samples,lang,prompt,WhisperModels.file(c,WhisperModels.vad).takeIf { it.isFile }?.path.orEmpty(),min(4,Runtime.getRuntime().availableProcessors()),cb); checkStop(); check(rc>0) { "Erreur Whisper ($rc)" }; if(lang=="auto" && result.isNotEmpty()) lang=WhisperNative.language(rc-1)
            }
            offset+=n; System.arraycopy(pcm,n,pcm,0,used-n); used-=n
        }
        fun push(x:Float) {
            pcm[used++]=x
            if(used==pcm.size) {
                // Prefer a quiet 200 ms boundary in the last 5 seconds; never discard samples.
                var best=used; var score=Double.MAX_VALUE; val step=3200
                for(i in used-5*16000 until used-step step step) { var e=0.0; for(j in i until i+step) e+=pcm[j]*pcm[j]; if(e<score){score=e;best=i+step/2} }
                process(best)
            }
        }
        try {
            PcmDecoder.decode(c,file,stop,{duration=it},::push)
            process(used);checkStop();progress(100)
            return Transcript("whisper-${model.id}",lang,result.sortedBy{it.start})
        } finally { WhisperNative.close(ptr) }
    }
}
