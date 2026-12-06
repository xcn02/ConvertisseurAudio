package fr.local.convertisseuraudio

import android.content.Context
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

internal object SherpaTranscriber {
    private const val stem = "epoch-29-avg-9-with-averaged-model"
    private val files = listOf(
        Triple("encoder-$stem.int8.onnx", 127, "47a94a7fdc8dff63d708be4ea0535747640224467f91e238311f1ddbdd09327e"),
        Triple("decoder-$stem.onnx", 3, "3ef2840b684440e26382af87b2174d25732a9f113f1965cd8abba7ffc5d033fb"),
        Triple("joiner-$stem.int8.onnx", 1, "fc2f3bb851a15a532c6f2422d53eecd1ca949f12b0897e07a852021c30481711"),
        Triple("tokens.txt", 1, "")
    )

    private fun dir(c: Context) = File(c.filesDir, "sherpa-fr-20230414")
    private fun part(c: Context, name: String) = File(dir(c), name)

    fun installed(c: Context): Boolean =
        part(c, "verified-v1").isFile && files.all { part(c, it.first).isFile }

    fun remove(c: Context) {
        dir(c).deleteRecursively()
    }

    fun download(c: Context, stop: AtomicBoolean, progress: (Int) -> Unit) {
        if (installed(c)) return
        val d = dir(c)
        d.mkdirs()
        check(d.usableSpace > 160_000_000L) { "Espace insuffisant" }
        part(c, "verified-v1").delete()
        for ((i, f) in files.withIndex()) {
            val (name, mb, sha) = f
            val dest = part(c, name)
            val tmp = File(d, "$name.part")
            val revision = if (name == "tokens.txt") {
                "e9e5b4274a3d907659f72958b16df33dea2f9f65"
            } else {
                "3db9565d9633758d6b87b9a7b3dc09ebfb6b2c73"
            }
            val conn = URL("https://huggingface.co/shaojieli/sherpa-onnx-streaming-zipformer-fr-2023-04-14/resolve/$revision/$name")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 20000
            try {
                check(conn.responseCode == 200 && conn.url.protocol == "https") { "Téléchargement Sherpa impossible" }
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                conn.inputStream.use { input ->
                    tmp.outputStream().buffered().use { out ->
                        val b = ByteArray(65536)
                        while (true) {
                            if (stop.get()) throw InterruptedException("Annulé")
                            val n = input.read(b)
                            if (n < 0) break
                            total += n
                            check(total < (mb + 3L) * 1_000_000L) { "Taille inattendue" }
                            digest.update(b, 0, n)
                            out.write(b, 0, n)
                            val len = conn.contentLengthLong
                            if (len > 0) {
                                progress(if (i == 0) (total * 95 / len).toInt().coerceIn(0, 95) else 95 + i)
                            }
                        }
                    }
                }
                check(total > 0)
                if (sha.isNotEmpty()) {
                    check(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == sha) {
                        "SHA-256 Sherpa incorrect"
                    }
                } else {
                    check(tmp.readLines().let {
                        it.size == 502 &&
                            it.firstOrNull() == "<blk> 0" &&
                            it.withIndex().all { (idx, line) -> line.substringAfterLast(' ').toIntOrNull() == idx }
                    }) { "Vocabulaire Sherpa invalide" }
                }
                check(tmp.renameTo(dest)) { "Installation Sherpa impossible" }
            } finally {
                conn.disconnect()
                tmp.delete()
            }
        }
        check(!stop.get())
        part(c, "verified-v1").writeText("1")
        progress(100)
    }

    fun transcribe(c: Context, file: AudioStorage.Recording, stop: AtomicBoolean, progress: (Int) -> Unit): Transcript {
        check(installed(c)) { "Modèle Sherpa absent" }
        val config = OnlineRecognizerConfig(
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = part(c, files[0].first).path,
                    decoder = part(c, files[1].first).path,
                    joiner = part(c, files[2].first).path
                ),
                tokens = part(c, "tokens.txt").path,
                numThreads = 2,
                modelType = "zipformer"
            ),
            enableEndpoint = false,
            decodingMethod = "greedy_search"
        )
        val recognizer = OnlineRecognizer(config = config)
        val result = mutableListOf<TranscriptSegment>()
        var duration = 0L
        var offset = 0L
        var used = 0
        val pcm = FloatArray(16000 * 20)

        fun checkStop() {
            if (stop.get()) throw InterruptedException("Annulé")
        }

        fun process(n: Int) {
            if (n == 0) return
            checkStop()
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(pcm.copyOf(n), 16000)
                stream.acceptWaveform(FloatArray(4800), 16000)
                stream.inputFinished()
                while (recognizer.isReady(stream)) {
                    checkStop()
                    recognizer.decode(stream)
                }
                val r = recognizer.getResult(stream)
                val text = r.text.trim()
                val length = n * 1000L / 16000L
                val start = offset * 1000L / 16000L
                if (text.isNotEmpty() && r.timestamps.isNotEmpty()) {
                    val a = (r.timestamps.first() * 1000).roundToLong().coerceIn(0, length)
                    val b = ((r.timestamps.last() * 1000).roundToLong() + 300L).coerceIn(a, length)
                    if (b > a) result.add(TranscriptSegment(start + a, start + b, text))
                }
            } finally {
                stream.release()
            }
            offset += n
            System.arraycopy(pcm, n, pcm, 0, used - n)
            used -= n
            if (duration > 0) progress((offset * 1000L / 16000L * 100L / duration).toInt().coerceIn(0, 99))
        }

        try {
            PcmDecoder.decode(c, file, stop, { duration = it }) { v ->
                pcm[used++] = v
                if (used == pcm.size) {
                    var best = used
                    var score = Double.MAX_VALUE
                    for (i in used - 32000 until used - 3200 step 3200) {
                        var e = 0.0
                        for (j in i until i + 3200) e += pcm[j] * pcm[j]
                        if (e < score) {
                            score = e
                            best = i + 1600
                        }
                    }
                    process(best)
                }
            }
            process(used)
            checkStop()
            progress(100)
            return Transcript("sherpa-zipformer-fr", "fr", result)
        } finally {
            recognizer.release()
        }
    }
}
