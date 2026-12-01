package fr.local.convertisseuraudio

import android.content.Context
import android.media.*
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

internal object WhisperNative {
    init { System.loadLibrary("voice_whisper") }
    external fun open(path:String):Long
    external fun run(handle:Long,samples:FloatArray,threads:Int,language:String):ByteArray?
    external fun cancel(handle:Long)
    external fun close(handle:Long)
}
internal object WhisperModels {
    data class Model(val name:String,val mib:Int,val sha:String)
    val models=listOf(Model("tiny",31,"818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7"),Model("base",57,"422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898"),Model("small",181,"ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb"))
    fun file(c:Context,m:Model)=File(File(c.filesDir,"whisper").apply { mkdirs() },"ggml-${m.name}-q5_1.bin")
    fun download(c:Context,m:Model,stop:AtomicBoolean,progress:(Int)->Unit) {
        val dest=file(c,m); val tmp=File(dest.path+".part"); val md=MessageDigest.getInstance("SHA-256")
        val connection=URL("https://huggingface.co/ggerganov/whisper.cpp/resolve/0b364b566045a405be7225ee1e415a073e04da77/${dest.name}").openConnection() as javax.net.ssl.HttpsURLConnection
        connection.connectTimeout=20000; connection.readTimeout=20000
        try {
            require(connection.responseCode==200) { "HTTP ${connection.responseCode}" }; val total=connection.contentLengthLong; var bytes=0L
            connection.inputStream.use { input -> tmp.outputStream().use { out -> val b=ByteArray(65536); while(true) { check(!stop.get()); val n=input.read(b); if(n<0) break; bytes+=n; require(bytes<=220L*1024*1024); out.write(b,0,n); md.update(b,0,n); if(total>0) progress((bytes*100/total).toInt().coerceIn(0,100)) } } }
            check(!stop.get()); require(md.digest().joinToString(""){ "%02x".format(it.toInt() and 255) }==m.sha) { "Empreinte SHA-256 incorrecte" }; check(tmp.renameTo(dest)) { "Impossible de sauvegarder le modèle" }
        } finally { connection.disconnect(); tmp.delete() }
    }
}
internal data class SpeechSegment(val start:Long,val end:Long,val text:String)
internal object SpeechText {
    fun encode(s:List<SpeechSegment>):String=JSONArray().apply { s.forEach { put(JSONObject().put("start",it.start).put("end",it.end).put("text",it.text)) } }.toString()
    fun decode(s:String):List<SpeechSegment> = if(s.isBlank()) emptyList() else JSONArray(s).let { a -> (0 until a.length()).map { a.getJSONObject(it).let { o -> SpeechSegment(o.getLong("start"),o.getLong("end"),o.getString("text")) } }.filter { it.start>=0 && it.end>it.start } }
    fun edited(s:List<SpeechSegment>,range:LongRange?,remove:Boolean):List<SpeechSegment> { if(range==null) return s; val a=range.first; val b=range.last; return s.mapNotNull { x -> if(remove) { when { x.end<=a -> x; x.start>=b -> x.copy(start=x.start-(b-a),end=x.end-(b-a)); else -> null } } else if(x.start>=a && x.end<=b) x.copy(start=x.start-a,end=x.end-a) else null } }
    fun srt(s:List<SpeechSegment>):String { fun t(ms:Long)=java.lang.String.format(java.util.Locale.ROOT,"%02d:%02d:%02d,%03d",ms/3600000,ms/60000%60,ms/1000%60,ms%1000)
        return s.mapIndexed { i,x -> "${i+1}\n${t(x.start)} --> ${t(x.end)}\n${x.text}\n" }.joinToString("\n") }
}
internal class WhisperJob {
    val stopped=AtomicBoolean(false); private var handle=0L
    @Synchronized fun cancel() { stopped.set(true); if(handle!=0L) WhisperNative.cancel(handle) }
    @Synchronized private fun attach(h:Long) { handle=h; if(stopped.get()) WhisperNative.cancel(h) }
    @Synchronized private fun release() { if(handle!=0L) WhisperNative.close(handle); handle=0 }
    fun transcribe(c:Context,source:AudioStorage.Recording,model:File,language:String,threads:Int,duration:Long,progress:(Int)->Unit):List<SpeechSegment> {
        check(!stopped.get()); val h=WhisperNative.open(model.path); require(h!=0L) { "Modèle illisible ou mémoire insuffisante" }; attach(h)
        val segments=mutableListOf<SpeechSegment>(); val pcm=FloatArray(16000*30); var count=0; var offset=0L
        fun flush() { if(count==0) return; check(!stopped.get()); val data=WhisperNative.run(h,pcm.copyOf(count),threads,language) ?: error("Transcription interrompue ou impossible"); val end=offset+count*1000L/16000; data.toString(Charsets.UTF_8).lineSequence().forEach { line -> val p=line.split('\t',limit=3); if(p.size==3) { val a=(offset+p[0].toLong()).coerceIn(offset,end); val b=(offset+p[1].toLong()).coerceIn(a,end); if(b>a && p[2].isNotBlank()) segments.add(SpeechSegment(a,b,p[2].trim())) } }; offset=end; count=0; progress((offset*100/duration.coerceAtLeast(1)).toInt().coerceIn(0,99)) }
        val extractor=MediaExtractor(); var codec:MediaCodec?=null
        try {
            if(source.uri!=null) extractor.setDataSource(c,source.uri,null) else extractor.setDataSource(source.file!!.path)
            val track=(0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true }; extractor.selectTrack(track)
            val fmt=extractor.getTrackFormat(track); var rate=fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); var channels=fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT); var encoding=2
            val decoder=MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!); codec=decoder; decoder.configure(fmt,null,null,0); decoder.start()
            val info=MediaCodec.BufferInfo(); var inputDone=false; var outputDone=false; var phase=0L; var sum=0.0; var frames=0
            while(!outputDone) { check(!stopped.get()); if(!inputDone) { val i=decoder.dequeueInputBuffer(10000); if(i>=0) { val b=decoder.getInputBuffer(i)!!; b.clear(); val n=extractor.readSampleData(b,0); if(n<0) { decoder.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone=true } else { decoder.queueInputBuffer(i,0,n,extractor.sampleTime,0); extractor.advance() } } }
                val o=decoder.dequeueOutputBuffer(info,10000)
                if(o==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { val f=decoder.outputFormat; rate=f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT); encoding=if(f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else 2; require(encoding==2 || encoding==4); require(rate>0 && channels>0) }
                else if(o>=0) { val b=decoder.getOutputBuffer(o)!!; b.position(info.offset); b.limit(info.offset+info.size); b.order(ByteOrder.LITTLE_ENDIAN); val width=if(encoding==4) 4 else 2
                    while(b.remaining()>=channels*width) { var v=0.0; repeat(channels) { v+=if(encoding==4) b.float.toDouble() else b.short/32768.0 }; v/=channels; sum+=v; frames++; phase+=16000; while(phase>=rate) { pcm[count++]=(if(frames>0) sum/frames else v).toFloat(); if(count==pcm.size) flush(); phase-=rate; sum=0.0; frames=0 } }; outputDone=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM !=0; decoder.releaseOutputBuffer(o,false) }
            }; flush(); check(!stopped.get()); progress(100); return segments
        } finally { runCatching { codec?.release() }; extractor.release(); release() }
    }
}
