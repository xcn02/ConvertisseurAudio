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
internal class WhisperCallbacks(private val stop:AtomicBoolean,private val update:(Int)->Unit,private val add:(Long,Long,String)->Unit) {
    fun cancelled()=stop.get()
    fun progress(p:Int)=update(p)
    fun segment(a:Long,b:Long,text:ByteArray)=add(a,b,text.toString(Charsets.UTF_8))
}
internal data class TranscriptSegment(val start:Long,val end:Long,val text:String)
internal data class Transcript(val model:String,val language:String,val segments:List<TranscriptSegment>) {
    fun json():JSONObject=JSONObject().put("model",model).put("language",language).put("segments",JSONArray().apply { segments.forEach { put(JSONObject().put("start",it.start).put("end",it.end).put("text",it.text)) } })
    fun export(type:String):String=when(type) {
        "srt","vtt" -> (if(type=="vtt") "WEBVTT\n\n" else "")+segments.mapIndexed { i,s -> (if(type=="srt") "${i+1}\n" else "")+"${stamp(s.start,type=="srt")} --> ${stamp(s.end,type=="srt")}\n${s.text}\n" }.joinToString("\n")
        else -> segments.joinToString("\n") { "[${stamp(it.start,false)}] ${it.text}" }
    }
    companion object {
        fun stamp(ms:Long,comma:Boolean=false):String=String.format(java.util.Locale.ROOT,"%02d:%02d:%02d%s%03d",ms/3600000,ms/60000%60,ms/1000%60,if(comma) "," else ".",ms%1000)
        fun parse(j:JSONObject):Transcript { val a=j.getJSONArray("segments"); return Transcript(j.getString("model"),j.getString("language"),(0 until a.length()).map { i -> a.getJSONObject(i).let { TranscriptSegment(it.getLong("start"),it.getLong("end"),it.getString("text")) } }.filter { it.start>=0 && it.end>it.start }.sortedBy { it.start }) }
    }
}
/** Decode sequentially; bounded PCM memory. Downmix then integrate samples into 16 kHz bins (anti-aliasing box filter). */
internal object WhisperTranscriber {
    fun transcribe(c:Context,file:AudioStorage.Recording,model:WhisperModels.Model,language:String,stop:AtomicBoolean,progress:(Int)->Unit):Transcript {
        val ptr=WhisperNative.open(WhisperModels.file(c,model).path); check(ptr!=0L) { "Modèle Whisper illisible" }
        val extractor=MediaExtractor(); var decoder:MediaCodec?=null
        val result=ArrayList<TranscriptSegment>(); var lang=language; var offset=0L; var used=0; val pcm=FloatArray(16000*90); var duration=0L
        fun checkStop(){ if(stop.get()) throw InterruptedException("Annulé") }
        fun process(n:Int) {
            if(n<=0) return; checkStop()
            val from=offset*1000/16000; val end=(offset+n)*1000/16000
            val samples=pcm.copyOf(n); val energy=samples.sumOf { (it*it).toDouble() }/n
            // Skip only digital or near-digital silence; quiet speech otherwise goes through Whisper.
            if(energy>1e-10) {
                val prompt=result.takeLast(4).joinToString(" "){it.text}.takeLast(400)
                val cb=WhisperCallbacks(stop,{ p -> if(duration>0) progress(((from+(end-from)*p/100)*100/duration).toInt().coerceIn(0,99)) },{ a,b,t ->
                    val start=(from+a).coerceIn(from,end); val finish=(from+b).coerceIn(start,end); val text=t.trim()
                    if(text.isNotEmpty() && finish>start) result.add(TranscriptSegment(start,finish,text))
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
            if(file.uri!=null) extractor.setDataSource(c,file.uri,null) else extractor.setDataSource(file.file!!.path)
            val track=(0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true }
            val fmt=extractor.getTrackFormat(track); extractor.selectTrack(track)
            if(fmt.containsKey(MediaFormat.KEY_DURATION)) duration=fmt.getLong(MediaFormat.KEY_DURATION)/1000
            var rate=fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); var channels=fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT); var encoding=AudioFormat.ENCODING_PCM_16BIT
            val codec=MediaCodec.createDecoderByType(requireNotNull(fmt.getString(MediaFormat.KEY_MIME))); decoder=codec; codec.configure(fmt,null,null,0); codec.start()
            var phase=0; var sum=0.0; var weight=0
            fun frame(v:Float) { var left=16000; while(left>0) { val take=min(left,rate-phase); sum+=v*take; weight+=take; phase+=take; left-=take; if(phase==rate){push((sum/weight).toFloat());phase=0;sum=0.0;weight=0} } }
            val info=MediaCodec.BufferInfo(); var inDone=false; var outDone=false; var stalls=0
            while(!outDone) {
                checkStop(); var advance=false
                if(!inDone) { val i=codec.dequeueInputBuffer(10000); if(i>=0){ val b=codec.getInputBuffer(i)!!.apply{clear()}; val n=extractor.readSampleData(b,0); if(n<0){codec.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inDone=true}else{codec.queueInputBuffer(i,0,n,extractor.sampleTime,0);extractor.advance()};advance=true } }
                val o=codec.dequeueOutputBuffer(info,10000)
                if(o==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){ val f=codec.outputFormat; val r=f.getInteger(MediaFormat.KEY_SAMPLE_RATE); if(r!=rate){check(offset==0L && used==0){"Fréquence variable non prise en charge"};rate=r};channels=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);encoding=if(f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT;check(rate>0 && channels>0 && encoding in listOf(AudioFormat.ENCODING_PCM_16BIT,AudioFormat.ENCODING_PCM_FLOAT)){"PCM non pris en charge"};advance=true }
                else if(o>=0){ try { val b=codec.getOutputBuffer(o); if(b!=null && info.size>0){b.position(info.offset);b.limit(info.offset+info.size);b.order(ByteOrder.LITTLE_ENDIAN);val bytes=if(encoding==AudioFormat.ENCODING_PCM_FLOAT)4 else 2;while(b.remaining()>=channels*bytes){var v=0f;repeat(channels){v+=if(bytes==4)b.float else b.short/32768f};frame((v/channels).coerceIn(-1f,1f))}};outDone=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0 } finally {codec.releaseOutputBuffer(o,false)};advance=true }
                stalls=if(advance)0 else stalls+1;check(stalls<500){"Décodeur audio bloqué"}
            }
            if(weight>0)push((sum/weight).toFloat());process(used);checkStop();progress(100)
            return Transcript(model.id,lang,result.sortedBy{it.start})
        } finally { runCatching { decoder?.release() }; extractor.release(); WhisperNative.close(ptr) }
    }
}
