package fr.local.convertisseuraudio

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class TranscriptSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val uncertain: Boolean = false
)

internal data class TranscriptVersion(
    val id: Long,
    val sourceKey: String,
    val createdAt: Long,
    val engine: String,
    val language: String,
    val label: String,
    val segments: List<TranscriptSegment>,
    val fullText: String,
    val isActive: Boolean
)

internal object TranscriptionFormats {
    fun segmentsToJson(segments: List<TranscriptSegment>): String {
        val arr = JSONArray()
        segments.forEach { s ->
            arr.put(
                JSONObject()
                    .put("startMs", s.startMs)
                    .put("endMs", s.endMs)
                    .put("text", s.text)
                    .put("uncertain", s.uncertain)
            )
        }
        return arr.toString()
    }

    fun segmentsFromJson(raw: String): List<TranscriptSegment> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                TranscriptSegment(
                    startMs = o.optLong("startMs", 0L).coerceAtLeast(0L),
                    endMs = o.optLong("endMs", 0L).coerceAtLeast(0L),
                    text = o.optString("text", ""),
                    uncertain = o.optBoolean("uncertain", false)
                )
            }
        }.getOrDefault(emptyList())
    }

    fun buildPlainText(segments: List<TranscriptSegment>): String {
        return segments.joinToString(" ") { it.text.trim() }.replace(Regex("\\s+"), " ").trim()
    }

    fun toTxt(version: TranscriptVersion): String {
        if (version.segments.isEmpty()) return version.fullText
        return version.segments.joinToString("\n") { seg ->
            "[${formatClock(seg.startMs)}] ${seg.text.trim()}"
        }
    }

    fun toSrt(segments: List<TranscriptSegment>): String {
        return segments.mapIndexed { idx, seg ->
            val end = maxOf(seg.endMs, seg.startMs + 500L)
            "${idx + 1}\n${formatSrtTime(seg.startMs)} --> ${formatSrtTime(end)}\n${seg.text.trim()}\n"
        }.joinToString("\n")
    }

    fun toVtt(segments: List<TranscriptSegment>): String {
        val body = segments.joinToString("\n") { seg ->
            val end = maxOf(seg.endMs, seg.startMs + 500L)
            "${formatVttTime(seg.startMs)} --> ${formatVttTime(end)}\n${seg.text.trim()}\n"
        }
        return "WEBVTT\n\n$body"
    }

    fun formatClock(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(Locale.FRANCE, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.FRANCE, "%02d:%02d", m, s)
    }

    private fun formatSrtTime(ms: Long): String {
        val t = ms.coerceAtLeast(0L)
        val h = t / 3600000L
        val m = (t / 60000L) % 60L
        val s = (t / 1000L) % 60L
        val rem = t % 1000L
        return String.format(Locale.ROOT, "%02d:%02d:%02d,%03d", h, m, s, rem)
    }

    private fun formatVttTime(ms: Long): String {
        val t = ms.coerceAtLeast(0L)
        val h = t / 3600000L
        val m = (t / 60000L) % 60L
        val s = (t / 1000L) % 60L
        val rem = t % 1000L
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", h, m, s, rem)
    }
}
