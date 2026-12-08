package fr.local.convertisseuraudio

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

internal object WhisperModels {
    data class Spec(
        val id: String,
        val label: String,
        val sizeText: String,
        val fileName: String,
        val url: String
    )

    val specs = listOf(
        Spec(
            id = "whisper_tiny",
            label = "Whisper Tiny Q5_1",
            sizeText = "~32 Mo · Rapide",
            fileName = "ggml-tiny-q5_1.bin",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin"
        ),
        Spec(
            id = "whisper_base",
            label = "Whisper Base Q5_1",
            sizeText = "~60 Mo · Conseillé",
            fileName = "ggml-base-q5_1.bin",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin"
        ),
        Spec(
            id = "whisper_small",
            label = "Whisper Small Q5_1",
            sizeText = "~190 Mo · Précis",
            fileName = "ggml-small-q5_1.bin",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q5_1.bin"
        )
    )

    fun dir(context: Context): File = File(context.filesDir, "whisper-models").apply { mkdirs() }

    fun fileFor(context: Context, id: String): File? {
        val spec = specs.firstOrNull { it.id == id } ?: return null
        return File(dir(context), spec.fileName)
    }

    fun isInstalled(context: Context, id: String): Boolean {
        val f = fileFor(context, id) ?: return false
        return f.exists() && f.length() > 1_000_000L && isValidGgml(f)
    }

    fun delete(context: Context, id: String): Boolean {
        return fileFor(context, id)?.delete() ?: false
    }

    fun download(
        context: Context,
        id: String,
        isCancelled: () -> Boolean,
        onProgress: (Int) -> Unit
    ) {
        val spec = specs.firstOrNull { it.id == id } ?: error("Modèle inconnu")
        val dest = File(dir(context), spec.fileName)
        val tmp = File(dir(context), "${spec.fileName}.tmp")
        tmp.delete()

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(spec.url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20000
                readTimeout = 30000
                setRequestProperty("User-Agent", "ConvertisseurAudio/0.12")
            }
            val code = conn.responseCode
            check(code in 200..299) { "Téléchargement impossible (HTTP $code)" }
            val total = conn.contentLengthLong
            var readTotal = 0L
            val buf = ByteArray(16 * 1024)
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    while (true) {
                        check(!isCancelled()) { "Téléchargement annulé" }
                        val r = input.read(buf)
                        if (r < 0) break
                        output.write(buf, 0, r)
                        readTotal += r
                        if (total > 0) {
                            onProgress(((readTotal * 100L) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            check(tmp.length() > 1_000_000L && isValidGgml(tmp)) { "Fichier modèle incomplet ou invalide" }
            if (dest.exists()) dest.delete()
            check(tmp.renameTo(dest)) { "Impossible d'enregistrer le modèle" }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        } finally {
            conn?.disconnect()
        }
    }

    private fun isValidGgml(file: File): Boolean {
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 16) return false
                val b0 = raf.read()
                val b1 = raf.read()
                val b2 = raf.read()
                val b3 = raf.read()
                // 'lmgg' (0x67676d6c little-endian) or 'ggml' / 'GGUF'
                val magic = (b0 and 0xff) or ((b1 and 0xff) shl 8) or ((b2 and 0xff) shl 16) or ((b3 and 0xff) shl 24)
                magic == 0x67676d6c || magic == 0x67676d66 || magic == 0x46554747
            }
        }.getOrDefault(false)
    }
}
