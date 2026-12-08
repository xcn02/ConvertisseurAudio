package fr.local.convertisseuraudio

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.math.roundToLong

internal object TranscriptionEngines {
    const val ENGINE_WHISPER_TINY = "whisper_tiny"
    const val ENGINE_WHISPER_BASE = "whisper_base"
    const val ENGINE_WHISPER_SMALL = "whisper_small"
    const val ENGINE_GEMINI = "gemini"
    const val ENGINE_GROQ_TURBO = "groq_turbo"
    const val ENGINE_GROQ_V3 = "groq_v3"

    val geminiModels = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-4-hydrogen"
    )

    val languages = listOf(
        "fr" to "Français",
        "auto" to "Détection automatique",
        "en" to "Anglais",
        "es" to "Espagnol",
        "de" to "Allemand",
        "it" to "Italien"
    )

    data class EngineChoice(val id: String, val label: String, val isCloud: Boolean)

    fun availableEngines(context: Context): List<EngineChoice> {
        val list = mutableListOf<EngineChoice>()
        WhisperModels.specs.forEach { spec ->
            val installed = WhisperModels.isInstalled(context, spec.id)
            val suffix = if (installed) " · Prêt" else " · À télécharger"
            list.add(EngineChoice(spec.id, "${spec.label}$suffix", false))
        }
        val geminiOk = CloudKeys.hasKey(context, CloudKeys.PROVIDER_GEMINI)
        list.add(
            EngineChoice(
                ENGINE_GEMINI,
                "Gemini (clé personnelle)" + if (geminiOk) " · Prêt" else " · Clé requise",
                true
            )
        )
        val groqOk = CloudKeys.hasKey(context, CloudKeys.PROVIDER_GROQ)
        list.add(
            EngineChoice(
                ENGINE_GROQ_TURBO,
                "Groq Whisper Large v3 Turbo" + if (groqOk) " · Prêt" else " · Clé requise",
                true
            )
        )
        list.add(
            EngineChoice(
                ENGINE_GROQ_V3,
                "Groq Whisper Large v3" + if (groqOk) " · Prêt" else " · Clé requise",
                true
            )
        )
        return list
    }

    fun engineDisplayName(id: String): String = when (id) {
        ENGINE_WHISPER_TINY -> "Whisper Tiny"
        ENGINE_WHISPER_BASE -> "Whisper Base"
        ENGINE_WHISPER_SMALL -> "Whisper Small"
        ENGINE_GEMINI -> "Gemini"
        ENGINE_GROQ_TURBO -> "Groq v3 Turbo"
        ENGINE_GROQ_V3 -> "Groq v3"
        else -> id
    }

    fun isCloud(id: String): Boolean = id == ENGINE_GEMINI || id == ENGINE_GROQ_TURBO || id == ENGINE_GROQ_V3

    fun transcribe(
        context: Context,
        recording: AudioStorage.Recording,
        engineId: String,
        language: String,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): List<TranscriptSegment> {
        onProgress(3, "Décodage audio 16 kHz…")
        val pcm = PcmDecoder.decode16kMono(context, recording, isCancelled)
        check(pcm.isNotEmpty()) { "Audio vide ou illisible" }

        return when (engineId) {
            ENGINE_WHISPER_TINY, ENGINE_WHISPER_BASE, ENGINE_WHISPER_SMALL ->
                transcribeWhisper(context, pcm, engineId, language, isCancelled, onProgress)
            ENGINE_GEMINI ->
                transcribeGemini(context, pcm, language, isCancelled, onProgress)
            ENGINE_GROQ_TURBO, ENGINE_GROQ_V3 ->
                transcribeGroq(context, pcm, engineId, language, isCancelled, onProgress)
            else -> error("Moteur inconnu : $engineId")
        }
    }

    private fun transcribeWhisper(
        context: Context,
        pcm: ShortArray,
        engineId: String,
        language: String,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): List<TranscriptSegment> {
        check(WhisperModels.isInstalled(context, engineId)) {
            "Le modèle ${engineDisplayName(engineId)} n'est pas encore téléchargé. Ouvre Réglages des moteurs."
        }
        val modelPath = requireNotNull(WhisperModels.fileFor(context, engineId)).absolutePath
        onProgress(8, "Chargement du modèle ${engineDisplayName(engineId)}…")
        val ctxPtr = WhisperNative.init(modelPath)
        check(ctxPtr != 0L) { "Impossible de charger le modèle Whisper" }

        try {
            val chunks = PcmDecoder.splitQuietChunks(pcm, 30)
            val allSegments = mutableListOf<TranscriptSegment>()
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

            chunks.forEachIndexed { idx, chunk ->
                check(!isCancelled()) { "Transcription annulée" }
                val basePct = 10 + (idx * 88) / chunks.size.coerceAtLeast(1)
                val nextPct = 10 + ((idx + 1) * 88) / chunks.size.coerceAtLeast(1)
                onProgress(basePct, "Whisper local · bloc ${idx + 1}/${chunks.size}")

                if (chunk.rms() < 0.002) {
                    return@forEachIndexed
                }
                val chunkSegments = mutableListOf<TranscriptSegment>()
                val callback = object : WhisperProgressCallback {
                    override fun onProgress(percent: Int) {
                        val mapped = basePct + ((nextPct - basePct) * percent.coerceIn(0, 100)) / 100
                        onProgress(mapped, "Whisper local · bloc ${idx + 1}/${chunks.size}")
                    }

                    override fun isCancelled(): Boolean = isCancelled()

                    override fun onSegment(
                        startMs: Long,
                        endMs: Long,
                        text: String,
                        noSpeechProb: Float,
                        avgProb: Float
                    ) {
                        val cleaned = text.trim()
                        if (cleaned.isEmpty()) return
                        // Filter strong silence hallucinations while keeping weak speech flagged
                        if (noSpeechProb > 0.85f && avgProb < 0.30f) return
                        val uncertain = noSpeechProb > 0.55f && avgProb < 0.50f
                        chunkSegments.add(
                            TranscriptSegment(
                                startMs = chunk.offsetMs + startMs.coerceAtLeast(0L),
                                endMs = chunk.offsetMs + maxOf(endMs, startMs + 300L),
                                text = cleaned,
                                uncertain = uncertain
                            )
                        )
                    }
                }
                val rc = WhisperNative.transcribe(
                    ctxPtr,
                    chunk.toFloatArray(),
                    language,
                    threads,
                    callback
                )
                check(!isCancelled()) { "Transcription annulée" }
                check(rc == 0) { "Erreur Whisper (code $rc)" }
                allSegments.addAll(chunkSegments)
            }
            onProgress(100, "Terminé")
            return allSegments
        } finally {
            WhisperNative.free(ctxPtr)
        }
    }

    private fun transcribeGemini(
        context: Context,
        pcm: ShortArray,
        language: String,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): List<TranscriptSegment> {
        val apiKey = CloudKeys.get(context, CloudKeys.PROVIDER_GEMINI)
        check(apiKey.isNotBlank()) { "Clé API Gemini absente. Configure-la dans Réglages des moteurs." }
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val model = prefs.getString("gemini_model", geminiModels.first())
            ?.trim()?.takeIf { it.isNotEmpty() } ?: geminiModels.first()

        val chunks = PcmDecoder.splitQuietChunks(pcm, 45)
        val allSegments = mutableListOf<TranscriptSegment>()

        chunks.forEachIndexed { idx, chunk ->
            check(!isCancelled()) { "Transcription annulée" }
            val pct = 10 + (idx * 88) / chunks.size.coerceAtLeast(1)
            onProgress(pct, "Gemini ($model) · bloc ${idx + 1}/${chunks.size}")

            if (chunk.rms() < 0.002) {
                return@forEachIndexed
            }

            val wavBytes = PcmDecoder.encodeWav(chunk.samples)
            val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
            val langInstruction = if (language == "auto") {
                "Transcribe the audio verbatim in its spoken language."
            } else {
                "Transcribe the audio verbatim in language code '$language'."
            }
            val prompt = "$langInstruction Split into natural spoken phrases with accurate startSec and endSec timestamps relative to this clip (0.0 to ${(chunk.samples.size / 16000.0)}). If there is only silence or unintelligible noise, return an empty segments array. Mark uncertain=true only when words are hard to hear."

            val body = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray()
                                .put(
                                    JSONObject().put(
                                        "inline_data",
                                        JSONObject()
                                            .put("mime_type", "audio/wav")
                                            .put("data", b64)
                                    )
                                )
                                .put(JSONObject().put("text", prompt))
                        )
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.0)
                        .put("responseMimeType", "application/json")
                        .put(
                            "responseSchema",
                            JSONObject()
                                .put("type", "OBJECT")
                                .put(
                                    "properties",
                                    JSONObject().put(
                                        "segments",
                                        JSONObject()
                                            .put("type", "ARRAY")
                                            .put(
                                                "items",
                                                JSONObject()
                                                    .put("type", "OBJECT")
                                                    .put(
                                                        "properties",
                                                        JSONObject()
                                                            .put("startSec", JSONObject().put("type", "NUMBER"))
                                                            .put("endSec", JSONObject().put("type", "NUMBER"))
                                                            .put("text", JSONObject().put("type", "STRING"))
                                                            .put("uncertain", JSONObject().put("type", "BOOLEAN"))
                                                    )
                                                    .put(
                                                        "required",
                                                        JSONArray().put("startSec").put("endSec").put("text")
                                                    )
                                            )
                                    )
                                )
                                .put("required", JSONArray().put("segments"))
                        )
                )

            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val responseText = postJson(endpoint, mapOf("x-goog-api-key" to apiKey), body.toString(), apiKey, isCancelled)
            val root = JSONObject(responseText)
            val candidateText = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                .orEmpty()

            if (candidateText.isNotBlank()) {
                val parsed = JSONObject(candidateText)
                val segArr = parsed.optJSONArray("segments") ?: JSONArray()
                val chunkDurMs = chunk.samples.size * 1000L / PcmDecoder.TARGET_RATE
                for (i in 0 until segArr.length()) {
                    val s = segArr.getJSONObject(i)
                    val txt = s.optString("text", "").trim()
                    if (txt.isEmpty()) continue
                    val startRel = (s.optDouble("startSec", 0.0) * 1000.0).roundToLong().coerceIn(0L, chunkDurMs)
                    val endRel = (s.optDouble("endSec", startRel / 1000.0 + 1.0) * 1000.0).roundToLong().coerceIn(startRel + 200L, chunkDurMs.coerceAtLeast(startRel + 200L))
                    allSegments.add(
                        TranscriptSegment(
                            startMs = chunk.offsetMs + startRel,
                            endMs = chunk.offsetMs + endRel,
                            text = txt,
                            uncertain = s.optBoolean("uncertain", false)
                        )
                    )
                }
            }
        }
        onProgress(100, "Terminé")
        return allSegments
    }

    private fun transcribeGroq(
        context: Context,
        pcm: ShortArray,
        engineId: String,
        language: String,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): List<TranscriptSegment> {
        val apiKey = CloudKeys.get(context, CloudKeys.PROVIDER_GROQ)
        check(apiKey.isNotBlank()) { "Clé API Groq absente. Configure-la dans Réglages des moteurs." }

        val durationSec = pcm.size / PcmDecoder.TARGET_RATE.toLong()
        checkGroqQuota(context, durationSec)

        val model = if (engineId == ENGINE_GROQ_V3) "whisper-large-v3" else "whisper-large-v3-turbo"
        val chunks = PcmDecoder.splitQuietChunks(pcm, 90)
        val allSegments = mutableListOf<TranscriptSegment>()

        chunks.forEachIndexed { idx, chunk ->
            check(!isCancelled()) { "Transcription annulée" }
            val pct = 10 + (idx * 88) / chunks.size.coerceAtLeast(1)
            onProgress(pct, "Groq ($model) · bloc ${idx + 1}/${chunks.size}")

            if (chunk.rms() < 0.002) {
                return@forEachIndexed
            }
            val chunkSec = (chunk.samples.size / PcmDecoder.TARGET_RATE.toLong()).coerceAtLeast(1L)
            checkGroqQuota(context, chunkSec)

            val wavBytes = PcmDecoder.encodeWav(chunk.samples)
            val responseText = postGroqMultipart(apiKey, model, language, wavBytes, isCancelled)
            recordGroqUsage(context, chunkSec)

            val root = JSONObject(responseText)
            val segs = root.optJSONArray("segments")
            if (segs != null && segs.length() > 0) {
                for (i in 0 until segs.length()) {
                    val o = segs.getJSONObject(i)
                    val txt = o.optString("text", "").trim()
                    if (txt.isEmpty()) continue
                    val noSpeech = o.optDouble("no_speech_prob", 0.0)
                    val avgLogProb = o.optDouble("avg_logprob", -0.2)
                    if (noSpeech > 0.85 && avgLogProb < -1.1) continue
                    val uncertain = noSpeech > 0.55 || avgLogProb < -0.85
                    val startRel = (o.optDouble("start", 0.0) * 1000.0).roundToLong().coerceAtLeast(0L)
                    val endRel = (o.optDouble("end", startRel / 1000.0 + 1.0) * 1000.0).roundToLong().coerceAtLeast(startRel + 200L)
                    allSegments.add(
                        TranscriptSegment(
                            startMs = chunk.offsetMs + startRel,
                            endMs = chunk.offsetMs + endRel,
                            text = txt,
                            uncertain = uncertain
                        )
                    )
                }
            } else {
                val full = root.optString("text", "").trim()
                if (full.isNotEmpty()) {
                    val durMs = chunk.samples.size * 1000L / PcmDecoder.TARGET_RATE
                    allSegments.add(TranscriptSegment(chunk.offsetMs, chunk.offsetMs + durMs, full, false))
                }
            }
        }
        onProgress(100, "Terminé")
        return allSegments
    }

    fun hasSummaryKey(context: Context): Boolean {
        return CloudKeys.hasKey(context, CloudKeys.PROVIDER_GEMINI) ||
            CloudKeys.hasKey(context, CloudKeys.PROVIDER_GROQ)
    }

    fun summaryProviderLabel(context: Context): String {
        return when {
            CloudKeys.hasKey(context, CloudKeys.PROVIDER_GEMINI) -> "Gemini"
            CloudKeys.hasKey(context, CloudKeys.PROVIDER_GROQ) -> "Groq"
            else -> "Aucune clé"
        }
    }

    fun summarizeTranscript(context: Context, transcriptText: String): String {
        val cleaned = transcriptText.trim()
        check(cleaned.isNotEmpty()) { "La transcription est vide" }
        val clipped = if (cleaned.length > 60000) cleaned.take(60000) + "\n[…]" else clippedOrSelf(cleaned)
        val prompt = buildString {
            appendLine("Résume en français de manière fidèle, claire et concise cette transcription.")
            appendLine("Structure souhaitée :")
            appendLine("• Sujet : 1 phrase courte")
            appendLine("• Points clés : puces concises")
            appendLine("• Actions / décisions : si mentionnées")
            appendLine()
            appendLine("Transcription :")
            append(clipped)
        }

        val geminiKey = CloudKeys.get(context, CloudKeys.PROVIDER_GEMINI)
        if (geminiKey.isNotBlank()) {
            val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val model = prefs.getString("gemini_model", geminiModels.first())
                ?.trim()?.takeIf { it.isNotEmpty() } ?: geminiModels.first()
            val body = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", prompt))
                        )
                    )
                )
                .put("generationConfig", JSONObject().put("temperature", 0.2))
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val responseText = postJson(endpoint, mapOf("x-goog-api-key" to geminiKey), body.toString(), geminiKey) { false }
            val result = JSONObject(responseText)
                .optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.trim()
                .orEmpty()
            check(result.isNotEmpty()) { "Réponse vide de Gemini" }
            return result
        }

        val groqKey = CloudKeys.get(context, CloudKeys.PROVIDER_GROQ)
        check(groqKey.isNotBlank()) {
            "Aucune clé API Gemini ou Groq configurée. Ajoute-en une dans Réglages des moteurs."
        }
        val body = JSONObject()
            .put("model", "llama-3.3-70b-versatile")
            .put("temperature", 0.2)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", prompt)
                )
            )
        val responseText = postJson(
            "https://api.groq.com/openai/v1/chat/completions",
            mapOf("Authorization" to "Bearer $groqKey"),
            body.toString(),
            groqKey
        ) { false }
        val result = JSONObject(responseText)
            .optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            ?.trim()
            .orEmpty()
        check(result.isNotEmpty()) { "Réponse vide de Groq" }
        return result
    }

    private fun clippedOrSelf(s: String): String = s

    fun testGeminiKey(apiKey: String, model: String): String {
        val cleaned = apiKey.trim()
        check(cleaned.isNotEmpty()) { "Clé vide" }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/${model.trim()}"
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 15000
                setRequestProperty("x-goog-api-key", cleaned)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.readText().orEmpty()
            check(code in 200..299) {
                val msg = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull()
                CloudKeys.sanitizeError("HTTP $code${if (!msg.isNullOrBlank()) " · $msg" else ""}", cleaned)
            }
            return "Connexion Gemini OK ($model)"
        } catch (e: Exception) {
            throw IllegalStateException(CloudKeys.sanitizeError(e.message, cleaned))
        } finally {
            conn?.disconnect()
        }
    }

    fun testGroqKey(apiKey: String): String {
        val cleaned = apiKey.trim()
        check(cleaned.isNotEmpty()) { "Clé vide" }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("https://api.groq.com/openai/v1/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 15000
                setRequestProperty("Authorization", "Bearer $cleaned")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.readText().orEmpty()
            check(code in 200..299) {
                val msg = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull()
                CloudKeys.sanitizeError("HTTP $code${if (!msg.isNullOrBlank()) " · $msg" else ""}", cleaned)
            }
            return "Connexion Groq OK"
        } catch (e: Exception) {
            throw IllegalStateException(CloudKeys.sanitizeError(e.message, cleaned))
        } finally {
            conn?.disconnect()
        }
    }

    fun groqUsageSummary(context: Context): Pair<Long, Long> {
        val entries = readGroqQuota(context)
        val now = System.currentTimeMillis()
        val hourSec = entries.filter { now - it.first <= 3600_000L }.sumOf { it.second }
        val daySec = entries.filter { now - it.first <= 86400_000L }.sumOf { it.second }
        return hourSec to daySec
    }

    private fun checkGroqQuota(context: Context, neededSec: Long) {
        val (hourSec, daySec) = groqUsageSummary(context)
        check(hourSec + neededSec <= 7200L) {
            "Plafond local Groq atteint (2 h / heure). Réessaie plus tard ou utilise Whisper local."
        }
        check(daySec + neededSec <= 28800L) {
            "Plafond local Groq atteint (8 h / 24 h). Réessaie plus tard ou utilise Whisper local."
        }
    }

    private fun readGroqQuota(context: Context): List<Pair<Long, Long>> {
        val prefs = context.getSharedPreferences("groq_quota", Context.MODE_PRIVATE)
        val raw = prefs.getString("history", "").orEmpty()
        val now = System.currentTimeMillis()
        return raw.split(';').mapNotNull { item ->
            val p = item.split(':')
            if (p.size == 2) {
                val ts = p[0].toLongOrNull()
                val sec = p[1].toLongOrNull()
                if (ts != null && sec != null && now - ts <= 86400_000L) ts to sec else null
            } else null
        }
    }

    private fun recordGroqUsage(context: Context, sec: Long) {
        val entries = readGroqQuota(context).toMutableList()
        entries.add(System.currentTimeMillis() to sec)
        val serialized = entries.joinToString(";") { "${it.first}:${it.second}" }
        context.getSharedPreferences("groq_quota", Context.MODE_PRIVATE)
            .edit().putString("history", serialized).apply()
    }

    private fun postJson(
        endpoint: String,
        headers: Map<String, String>,
        jsonBody: String,
        secretToMask: String,
        isCancelled: () -> Boolean
    ): String {
        check(!isCancelled()) { "Transcription annulée" }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 20000
                readTimeout = 60000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            check(!isCancelled()) { "Transcription annulée" }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val response = stream?.bufferedReader()?.readText().orEmpty()
            if (code == 429) error("Limite de requêtes atteinte (HTTP 429). Aucune relance automatique.")
            check(code in 200..299) {
                val errMsg = runCatching { JSONObject(response).optJSONObject("error")?.optString("message") }.getOrNull()
                CloudKeys.sanitizeError(
                    "Erreur API HTTP $code${if (!errMsg.isNullOrBlank()) " · $errMsg" else ""}",
                    secretToMask
                )
            }
            return response
        } catch (e: Exception) {
            throw IllegalStateException(CloudKeys.sanitizeError(e.message, secretToMask))
        } finally {
            conn?.disconnect()
        }
    }

    private fun postGroqMultipart(
        apiKey: String,
        model: String,
        language: String,
        wavBytes: ByteArray,
        isCancelled: () -> Boolean
    ): String {
        check(!isCancelled()) { "Transcription annulée" }
        val boundary = "----ConvertisseurAudio${UUID.randomUUID().toString().replace("-", "")}"
        var conn: HttpURLConnection? = null
        try {
            val payload = ByteArrayOutputStream()
            val out = DataOutputStream(payload)
            fun writeField(name: String, value: String) {
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                out.write(value.toByteArray(Charsets.UTF_8))
                out.writeBytes("\r\n")
            }
            writeField("model", model)
            writeField("response_format", "verbose_json")
            writeField("timestamp_granularities[]", "segment")
            if (language != "auto") writeField("language", language)

            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"chunk.wav\"\r\n")
            out.writeBytes("Content-Type: audio/wav\r\n\r\n")
            out.write(wavBytes)
            out.writeBytes("\r\n--$boundary--\r\n")
            out.flush()

            conn = (URL("https://api.groq.com/openai/v1/audio/transcriptions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 20000
                readTimeout = 60000
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setFixedLengthStreamingMode(payload.size())
            }
            conn.outputStream.use { payload.writeTo(it) }
            check(!isCancelled()) { "Transcription annulée" }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val response = stream?.bufferedReader()?.readText().orEmpty()
            if (code == 429) error("Limite Groq atteinte (HTTP 429). Travail arrêté sans relance.")
            check(code in 200..299) {
                val errMsg = runCatching { JSONObject(response).optJSONObject("error")?.optString("message") }.getOrNull()
                CloudKeys.sanitizeError(
                    "Erreur Groq HTTP $code${if (!errMsg.isNullOrBlank()) " · $errMsg" else ""}",
                    apiKey
                )
            }
            return response
        } catch (e: Exception) {
            throw IllegalStateException(CloudKeys.sanitizeError(e.message, apiKey))
        } finally {
            conn?.disconnect()
        }
    }
}
