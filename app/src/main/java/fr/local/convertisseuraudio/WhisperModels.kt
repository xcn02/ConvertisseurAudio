package fr.local.convertisseuraudio

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

internal object WhisperModels {
    data class Model(
        val id: String,
        val label: String,
        val mb: Int,
        val sha: String,
        val revision: String,
        val vad: Boolean = false
    ) {
        val name: String get() = if (vad) "ggml-silero-v5.1.2.bin" else "ggml-$id-q5_1.bin"
        val url: String get() = "https://huggingface.co/${if (vad) "ggml-org/whisper-vad" else "ggerganov/whisper.cpp"}/resolve/$revision/$name"
    }

    val models = listOf(
        Model("tiny", "Tiny · rapide", 32, "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7", "f281eb45af861ab5e5297d23694b7d46e090c02c"),
        Model("base", "Base · équilibré", 60, "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898", "f281eb45af861ab5e5297d23694b7d46e090c02c"),
        Model("small", "Small · précis", 190, "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", "0b364b566045a405be7225ee1e415a073e04da77")
    )
    val vad = Model("vad", "Silero VAD", 1, "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf", "e5614ed76a5dd4b03fad5068c89efcd2617a9d1e", true)
    val busy = AtomicBoolean(false)

    fun file(c: Context, m: Model): File =
        File(File(c.filesDir, "whisper-models").apply { mkdirs() }, m.name)

    fun installed(c: Context, m: Model): Boolean = file(c, m).isFile

    fun download(c: Context, m: Model, cancel: AtomicBoolean, progress: (Int) -> Unit) {
        val dest = file(c, m)
        val part = File(dest.path + ".part")
        require(dest.parentFile!!.usableSpace > (m.mb + 30L) * 1_000_000L) { "Espace libre insuffisant" }
        val connection = URL(m.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20000
        connection.readTimeout = 20000
        connection.instanceFollowRedirects = true
        try {
            check(connection.responseCode == 200 && connection.url.protocol == "https") {
                "Téléchargement HTTP ${connection.responseCode}"
            }
            val hash = MessageDigest.getInstance("SHA-256")
            val total = connection.contentLengthLong
            var count = 0L
            connection.inputStream.use { input ->
                part.outputStream().buffered().use { out ->
                    val b = ByteArray(65536)
                    while (true) {
                        if (cancel.get()) throw InterruptedException("Annulé")
                        val n = input.read(b)
                        if (n < 0) break
                        out.write(b, 0, n)
                        hash.update(b, 0, n)
                        count += n
                        check(count < (m.mb + 10L) * 1_000_000L) { "Taille inattendue" }
                        if (total > 0) progress((count * 100 / total).toInt().coerceIn(0, 100))
                    }
                }
            }
            check(hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == m.sha) {
                "Empreinte SHA-256 incorrecte"
            }
            check(!cancel.get()) { "Annulé" }
            check(part.renameTo(dest)) { "Impossible d’installer le modèle" }
        } finally {
            connection.disconnect()
            part.delete()
        }
    }
}
