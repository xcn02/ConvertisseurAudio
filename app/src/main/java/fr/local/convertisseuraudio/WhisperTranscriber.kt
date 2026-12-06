package fr.local.convertisseuraudio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

internal class WhisperCallbacks(
    private val stop: AtomicBoolean,
    private val onProgress: (Int) -> Unit,
    private val onSegment: (Long, Long, String, Boolean) -> Unit
) {
    fun progress(p: Int) = onProgress(p)
    fun segment(start: Long, end: Long, text: ByteArray, uncertain: Boolean) =
        onSegment(start, end, String(text, Charsets.UTF_8), uncertain)
    fun cancelled(): Boolean = stop.get()
}

internal object WhisperNative {
    init {
        System.loadLibrary("voice_whisper")
    }
    external fun open(path: String): Long
    external fun close(ptr: Long)
    external fun run(
        ptr: Long,
        samples: FloatArray,
        language: String,
        prompt: String,
        vadPath: String,
        threads: Int,
        cb: WhisperCallbacks
    ): Int
    external fun language(id: Int): String
}

internal data class TranscriptSegment(
    val start: Long,
    val end: Long,
    val text: String,
    val uncertain: Boolean = false
)

internal data class Transcript(
    val model: String,
    val language: String,
    val segments: List<TranscriptSegment>,
    val history: List<Transcript> = emptyList()
) {
    fun json(): JSONObject = JSONObject()
        .put("model", model)
        .put("language", language)
        .put("segments", JSONArray().apply {
            segments.forEach {
                put(
                    JSONObject()
                        .put("start", it.start)
                        .put("end", it.end)
                        .put("text", it.text)
                        .put("uncertain", it.uncertain)
                )
            }
        })
        .apply {
            if (history.isNotEmpty()) {
                put("history", JSONArray().apply {
                    history.forEach { put(it.copy(history = emptyList()).json()) }
                })
            }
        }

    fun export(kind: String): String = when (kind) {
        "srt" -> segments.mapIndexed { i, s ->
            "${i + 1}\n${stamp(s.start, true)} --> ${stamp(s.end, true)}\n${s.text}"
        }.joinToString("\n\n")
        "vtt" -> "WEBVTT\n\n" + segments.joinToString("\n\n") {
            "${stamp(it.start, false)} --> ${stamp(it.end, false)}\n${it.text}"
        }
        else -> segments.joinToString(" ") { it.text }
    }

    companion object {
        fun stamp(ms: Long, comma: Boolean = false): String = String.format(
            Locale.ROOT,
            "%02d:%02d:%02d%s%03d",
            ms / 3600000,
            ms / 60000 % 60,
            ms / 1000 % 60,
            if (comma) "," else ".",
            ms % 1000
        )

        fun parse(j: JSONObject): Transcript {
            val a = j.getJSONArray("segments")
            return Transcript(
                j.getString("model"),
                j.getString("language"),
                (0 until a.length()).map { i ->
                    a.getJSONObject(i).let {
                        TranscriptSegment(
                            it.getLong("start"),
                            it.getLong("end"),
                            it.getString("text"),
                            it.optBoolean("uncertain")
                        )
                    }
                }.filter { it.start >= 0 && it.end > it.start }.sortedBy { it.start },
                j.optJSONArray("history")?.let { h ->
                    (0 until h.length()).mapNotNull { i ->
                        runCatching { parse(h.getJSONObject(i)).copy(history = emptyList()) }.getOrNull()
                    }
                } ?: emptyList()
            )
        }
    }
}

/** Decode sequentially in 30 s chunks with quiet-cut selection and Silero VAD support. */
internal object WhisperTranscriber {
    fun transcribe(
        c: Context,
        file: AudioStorage.Recording,
        model: WhisperModels.Model,
        language: String,
        stop: AtomicBoolean,
        progress: (Int) -> Unit
    ): Transcript {
        val ptr = WhisperNative.open(WhisperModels.file(c, model).path)
        check(ptr != 0L) { "Modèle Whisper illisible" }
        val result = ArrayList<TranscriptSegment>()
        var lang = language
        var offset = 0L
        var used = 0
        val pcm = FloatArray(16000 * 30)
        var duration = 0L

        fun checkStop() {
            if (stop.get()) throw InterruptedException("Annulé")
        }

        fun process(n: Int) {
            if (n <= 0) return
            checkStop()
            val from = offset * 1000L / 16000L
            val end = (offset + n) * 1000L / 16000L
            val samples = pcm.copyOf(n)
            val energy = samples.sumOf { (it * it).toDouble() } / n
            if (energy > 1e-9) {
                val cb = WhisperCallbacks(
                    stop,
                    { p ->
                        if (duration > 0) {
                            progress(((from + (end - from) * p / 100L) * 100L / duration).toInt().coerceIn(0, 99))
                        }
                    },
                    { a, b, t, uncertain ->
                        val start = (from + a).coerceIn(from, end)
                        val finish = (from + b).coerceIn(start, end)
                        val text = t.trim()
                        if (text.isNotEmpty() && finish > start) {
                            result.add(TranscriptSegment(start, finish, text, uncertain))
                        }
                    }
                )
                val vadPath = WhisperModels.file(c, WhisperModels.vad).takeIf { it.isFile }?.path.orEmpty()
                val rc = WhisperNative.run(
                    ptr,
                    samples,
                    lang,
                    "",
                    vadPath,
                    min(4, Runtime.getRuntime().availableProcessors()),
                    cb
                )
                checkStop()
                check(rc > 0) { "Erreur Whisper ($rc)" }
                if (lang == "auto" && result.isNotEmpty()) lang = WhisperNative.language(rc - 1)
            }
            offset += n
            System.arraycopy(pcm, n, pcm, 0, used - n)
            used -= n
        }

        fun push(x: Float) {
            pcm[used++] = x
            if (used == pcm.size) {
                var best = used
                var score = Double.MAX_VALUE
                val step = 3200
                for (i in used - 5 * 16000 until used - step step step) {
                    var e = 0.0
                    for (j in i until i + step) e += pcm[j] * pcm[j]
                    if (e < score) {
                        score = e
                        best = i + step / 2
                    }
                }
                process(best)
            }
        }

        try {
            PcmDecoder.decode(c, file, stop, { duration = it }, ::push)
            process(used)
            checkStop()
            progress(100)
            return Transcript("whisper-${model.id}", lang, result.sortedBy { it.start })
        } finally {
            WhisperNative.close(ptr)
        }
    }
}
