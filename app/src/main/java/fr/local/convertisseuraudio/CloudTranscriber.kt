package fr.local.convertisseuraudio

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.roundToLong

internal object CloudKeys {
    private const val alias = "convertisseur_cloud_key_v1"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
    }

    private fun prefs(c: Context) = c.getSharedPreferences("transcription_keys", Context.MODE_PRIVATE)

    fun get(c: Context, provider: String): String? = runCatching {
        val parts = prefs(c).getString(provider, null)?.split(":") ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)).toString(Charsets.UTF_8)
    }.getOrNull()

    fun put(c: Context, provider: String, value: String) {
        if (value.isBlank()) {
            prefs(c).edit().remove(provider).apply()
            return
        }
        require(value.length <= 512 && value.none { it.isWhitespace() }) { "Clé API invalide" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val payload = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
        prefs(c).edit().putString(provider, payload).apply()
    }
}

/** Conservative local rolling quota for the two Groq models combined, not a billing guarantee. */
internal object CloudBudget {
    @Synchronized
    fun reserveGroq(c: Context, seconds: Long) {
        val p = c.getSharedPreferences("transcription_usage", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val a = runCatching { JSONArray(p.getString("groq", "[]")) }.getOrElse { JSONArray() }
        val fresh = JSONArray()
        var hour = 0L
        var day = 0L
        for (i in 0 until a.length()) {
            val x = a.optJSONObject(i) ?: continue
            val time = x.optLong("time")
            val n = x.optLong("seconds")
            if (time >= now - 86_400_000L) {
                fresh.put(x)
                day += n
                if (time >= now - 3_600_000L) hour += n
            }
        }
        val cost = seconds.coerceAtLeast(10)
        check(day + cost <= 28800 && hour + cost <= 7200) {
            "Limite locale Groq atteinte (8 h/24 h, 2 h/heure). Réessayer plus tard ou choisir un moteur local."
        }
        fresh.put(JSONObject().put("time", now).put("seconds", cost))
        check(p.edit().putString("groq", fresh.toString()).commit()) {
            "Impossible de conserver le compteur de quota"
        }
    }
}

internal object CloudTranscriber {
    private const val rate = 16000
    private const val google = "https://generativelanguage.googleapis.com"
    private const val geminiModel = "gemini-3.5-transcribe"

    private fun checkStop(stop: AtomicBoolean) {
        if (stop.get()) throw InterruptedException("Annulé")
    }

    private data class Reply(val body: String, val uploadUrl: String?)

    internal fun errorMessage(provider: String, stage: String, code: Int, body: String, key: String): String {
        val detail = runCatching {
            val e = JSONObject(body).optJSONObject("error") ?: return@runCatching ""
            listOf(e.optString("status"), e.optString("message"))
                .filter { it.isNotBlank() }
                .joinToString(" : ")
        }.getOrDefault("")
        val safe = detail
            .replace(key.takeIf { it.isNotEmpty() } ?: "\u0000", "[clé masquée]")
            .replace(Regex("https?://[^\\s]+"), "[URL masquée]")
            .replace(Regex("[A-Za-z0-9_+/=-]{48,}"), "[donnée masquée]")
            .replace(Regex("[\\p{Cntrl}]+"), " ")
            .take(700)
        val hint = when (code) {
            400 -> "Requête refusée par le fournisseur"
            401, 403 -> "Vérifier la clé, le projet et l’accès au modèle"
            429 -> "Quota ou limite API atteint. Aucune relance automatique"
            413 -> "Bloc audio trop volumineux"
            else -> "Erreur du fournisseur"
        }
        return "$provider · $stage · HTTP $code\n$hint" + if (safe.isBlank()) "" else "\n$safe"
    }

    private fun exchange(
        url: String,
        key: String,
        groq: Boolean,
        stage: String,
        method: String,
        body: ByteArray?,
        headers: Map<String, String>,
        stop: AtomicBoolean,
        sendKey: Boolean = true
    ): Reply {
        checkStop(stop)
        val target = URL(url)
        val expectedHost = if (groq) "api.groq.com" else "generativelanguage.googleapis.com"
        require(
            target.protocol == "https" &&
                target.host == expectedHost &&
                target.userInfo == null &&
                target.port in listOf(-1, 443)
        ) { "Adresse API non autorisée" }

        val conn = target.openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 20000
        conn.readTimeout = 120000
        conn.requestMethod = method
        if (sendKey) {
            conn.setRequestProperty(if (groq) "Authorization" else "x-goog-api-key", if (groq) "Bearer $key" else key)
        }
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        val finished = AtomicBoolean(false)
        val watcher = Thread {
            while (!finished.get()) {
                if (stop.get()) {
                    conn.disconnect()
                    break
                }
                runCatching { Thread.sleep(200) }
            }
        }
        watcher.start()
        try {
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching {
                    conn.errorStream?.bufferedReader()?.use { r ->
                        val chars = CharArray(8192)
                        val n = r.read(chars)
                        if (n > 0) String(chars, 0, n) else ""
                    }
                }.getOrNull().orEmpty()
                checkStop(stop)
                error(errorMessage(if (groq) "Groq" else "Gemini", stage, code, err, key))
            }
            val response = conn.inputStream.bufferedReader().use { it.readText() }
            return Reply(response, conn.getHeaderField("X-Goog-Upload-URL"))
        } catch (_: java.io.IOException) {
            checkStop(stop)
            throw IllegalStateException("${if (groq) "Groq" else "Gemini"} · $stage · erreur de connexion")
        } finally {
            finished.set(true)
            watcher.interrupt()
            conn.disconnect()
        }
    }

    private fun request(
        url: String,
        key: String,
        groq: Boolean,
        type: String,
        body: ByteArray,
        stop: AtomicBoolean
    ): JSONObject {
        val reply = exchange(url, key, groq, "transcription", "POST", body, mapOf("Content-Type" to type), stop)
        checkStop(stop)
        return JSONObject(reply.body)
    }

    internal fun testGemini(key: String, stop: AtomicBoolean): String {
        val reply = exchange(
            "$google/v1beta/models/$geminiModel",
            key,
            false,
            "vérification du modèle",
            "GET",
            null,
            emptyMap(),
            stop
        )
        checkStop(stop)
        return JSONObject(reply.body).optString("displayName", geminiModel)
    }

    private fun wav(samples: FloatArray, n: Int): ByteArray {
        val b = ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + n * 2)
            .put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1.toShort()).putShort(1.toShort())
            .putInt(rate).putInt(rate * 2)
            .putShort(2.toShort()).putShort(16.toShort())
            .put("data".toByteArray()).putInt(n * 2)
        for (i in 0 until n) b.putShort((samples[i].coerceIn(-1f, 1f) * 32767f).roundToLong().toInt().toShort())
        return b.array()
    }

    private fun groq(key: String, model: String, lang: String, wav: ByteArray, stop: AtomicBoolean): JSONObject {
        val boundary = "convertisseur-${UUID.randomUUID()}"
        val out = java.io.ByteArrayOutputStream()
        fun field(n: String, v: String) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$n\"\r\n\r\n$v\r\n".toByteArray())
        }
        field("model", model)
        field("response_format", "verbose_json")
        field("timestamp_granularities[]", "segment")
        field("temperature", "0")
        if (lang == "fr") field("language", "fr")
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
        out.write(wav)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        return request(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            key,
            true,
            "multipart/form-data; boundary=$boundary",
            out.toByteArray(),
            stop
        )
    }

    internal fun geminiBody(lang: String, fileUri: String): JSONObject {
        val mode = JSONObject().put("type", "verbatim").put("timestamp_granularities", JSONArray().put("word"))
        val config = JSONObject().put("mode", mode)
        if (lang == "fr") config.put("language_codes", JSONArray().put("fr-FR"))
        val input = JSONObject().put("type", "file").put("file_uri", fileUri)
        return JSONObject()
            .put("model", "models/$geminiModel")
            .put("store", false)
            .put("input", JSONArray().put(input))
            .put("generation_config", JSONObject().put("transcription_config", config))
    }

    private fun gemini(key: String, lang: String, wav: ByteArray, stop: AtomicBoolean): JSONObject {
        val init = exchange(
            "$google/upload/v1beta/files",
            key,
            false,
            "initialisation du fichier",
            "POST",
            JSONObject().put("file", JSONObject().put("display_name", "convertisseur-audio.wav")).toString().toByteArray(),
            mapOf(
                "Content-Type" to "application/json",
                "X-Goog-Upload-Protocol" to "resumable",
                "X-Goog-Upload-Command" to "start",
                "X-Goog-Upload-Header-Content-Length" to wav.size.toString(),
                "X-Goog-Upload-Header-Content-Type" to "audio/wav"
            ),
            stop
        )
        val upload = init.uploadUrl ?: error("Gemini : URL de téléversement absente")
        var name: String? = null
        var failure: Throwable? = null
        try {
            val uploaded = exchange(
                upload,
                key,
                false,
                "envoi du fichier",
                "POST",
                wav,
                mapOf(
                    "Content-Type" to "audio/wav",
                    "X-Goog-Upload-Offset" to "0",
                    "X-Goog-Upload-Command" to "upload, finalize"
                ),
                stop,
                sendKey = false
            )
            var file = JSONObject(uploaded.body).getJSONObject("file")
            val resource = file.getString("name")
            check(resource.matches(Regex("files/[A-Za-z0-9_-]+"))) { "Nom de fichier Gemini invalide" }
            name = resource
            checkStop(stop)
            var tries = 0
            while (file.optString("state") == "PROCESSING" && tries++ < 20) {
                checkStop(stop)
                Thread.sleep(1000)
                file = JSONObject(
                    exchange("$google/v1beta/$resource", key, false, "préparation du fichier", "GET", null, emptyMap(), stop).body
                )
            }
            val state = file.optString("state")
            check(state.isBlank() || state == "ACTIVE") { "Gemini : fichier non disponible ($state)" }
            val uri = file.getString("uri")
            return request(
                "$google/v1beta/interactions",
                key,
                false,
                "application/json",
                geminiBody(lang, uri).toString().toByteArray(),
                stop
            )
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            name?.let { resource ->
                try {
                    exchange(
                        "$google/v1beta/$resource",
                        key,
                        false,
                        "suppression du fichier temporaire",
                        "DELETE",
                        null,
                        emptyMap(),
                        AtomicBoolean(false)
                    )
                } catch (t: Throwable) {
                    val original = failure
                    val note = "Suppression du fichier temporaire Gemini non confirmée (expiration habituelle : 48 h)."
                    if (original != null) throw IllegalStateException("${original.localizedMessage}\n$note", original)
                    throw IllegalStateException(note, t)
                }
            }
        }
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun seconds(s: String): Long? =
        s.removeSuffix("s").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.let { (it * 1000).roundToLong() }

    internal fun groqSegments(j: JSONObject): List<TranscriptSegment> {
        val a = j.optJSONArray("segments") ?: error("Réponse Groq sans horodatages")
        return a.objects().mapNotNull { o ->
            val t = o.optString("text").trim()
            val x = o.optDouble("start")
            val y = o.optDouble("end")
            check(x.isFinite() && y.isFinite() && x >= 0 && y >= x) { "Horodatage Groq invalide" }
            if (t.isBlank() || (o.optDouble("no_speech_prob", 0.0) > 0.8 && o.optDouble("avg_logprob", 0.0) < -1.0)) {
                null
            } else {
                TranscriptSegment(
                    (x * 1000).roundToLong(),
                    (y * 1000).roundToLong(),
                    t,
                    o.optDouble("avg_logprob", 0.0) < -1.0 || o.optDouble("no_speech_prob", 0.0) > 0.6
                )
            }
        }
    }

    internal fun geminiSegments(j: JSONObject): List<TranscriptSegment> {
        check(j.optString("status") == "completed") { "Transcription Gemini non terminée" }
        val stepContents = j.optJSONArray("steps").objects()
            .filter { it.optString("type") == "model_output" }
            .flatMap { it.optJSONArray("content").objects() }
        val contents = if (stepContents.isNotEmpty()) stepContents else j.optJSONArray("outputs").objects()
        val words = contents.flatMap { it.optJSONArray("annotations").objects() }
            .filter { it.optString("type") == "word_info" }
            .map { o ->
                val a = seconds(o.optString("start_offset")) ?: error("Horodatage Gemini absent")
                val b = seconds(o.optString("end_offset")) ?: error("Horodatage Gemini absent")
                check(b >= a)
                TranscriptSegment(a, b, o.getString("text"))
            }
            .sortedBy { it.start }
        check(words.isNotEmpty() || contents.all { it.optString("text").isBlank() }) {
            "Gemini a renvoyé du texte sans horodatages"
        }
        check(contents.isNotEmpty()) { "Réponse Gemini vide" }
        val result = mutableListOf<TranscriptSegment>()
        var start = 0L
        var end = 0L
        var text = ""
        fun flush() {
            if (text.isNotBlank()) result.add(TranscriptSegment(start, end.coerceAtLeast(start + 1), text))
            text = ""
        }
        for (w in words) {
            if (text.isNotEmpty() && (w.start - end > 750 || w.end - start > 10000 || text.length > 140)) flush()
            if (text.isEmpty()) start = w.start
            text = if (text.isEmpty() || w.text.firstOrNull() in listOf('.', ',', ';', ':', '!', '?', '’', '\'')) {
                text + w.text
            } else {
                "$text ${w.text}"
            }
            end = w.end
            if (text.endsWith(".") || text.endsWith("?") || text.endsWith("!")) flush()
        }
        flush()
        return result
    }

    fun transcribe(
        c: Context,
        file: AudioStorage.Recording,
        model: String,
        lang: String,
        key: String,
        stop: AtomicBoolean,
        progress: (Int) -> Unit
    ): Transcript {
        val isGroq = model.startsWith("whisper-")
        require(isGroq || model == geminiModel)
        val pcm = FloatArray(rate * (if (isGroq) 120 else 45))
        var used = 0
        var offset = 0L
        var duration = 0L
        val result = mutableListOf<TranscriptSegment>()

        fun process(n: Int) {
            if (n == 0) return
            checkStop(stop)
            val start = offset * 1000L / rate
            val length = n * 1000L / rate
            if (isGroq) CloudBudget.reserveGroq(c, (n + rate - 1L) / rate)
            val wav = wav(pcm, n)
            val response = if (isGroq) groq(key, model, lang, wav, stop) else gemini(key, lang, wav, stop)
            val segments = if (isGroq) groqSegments(response) else geminiSegments(response)
            for (s in segments) {
                val a = s.start.coerceIn(0, length)
                val b = s.end.coerceIn(a, length)
                if (b > a) result.add(s.copy(start = start + a, end = start + b))
            }
            offset += n
            System.arraycopy(pcm, n, pcm, 0, used - n)
            used -= n
            if (duration > 0) progress((offset * 1000L / rate * 100L / duration).toInt().coerceIn(0, 99))
        }

        PcmDecoder.decode(c, file, stop, { duration = it }) { v ->
            pcm[used++] = v
            if (used == pcm.size) {
                var best = used
                var score = Double.MAX_VALUE
                for (i in used - rate * 4 until used - 3200 step 3200) {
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
        checkStop(stop)
        progress(100)
        return Transcript(model, lang, result.sortedBy { it.start })
    }
}
