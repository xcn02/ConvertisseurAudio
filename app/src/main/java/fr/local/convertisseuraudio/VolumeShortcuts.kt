package fr.local.convertisseuraudio

import android.content.SharedPreferences
import android.os.SystemClock
import android.view.KeyEvent

internal object VolumeShortcuts {
    fun parseCustom(raw: String?): List<Int> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',')
            .mapNotNull { token ->
                when (token.trim().uppercase()) {
                    "UP", "+" -> KeyEvent.KEYCODE_VOLUME_UP
                    "DOWN", "-" -> KeyEvent.KEYCODE_VOLUME_DOWN
                    else -> null
                }
            }
            .take(4)
    }

    fun encodeCustom(keys: List<Int>): String {
        return keys.take(4).joinToString(",") {
            if (it == KeyEvent.KEYCODE_VOLUME_UP) "UP" else "DOWN"
        }
    }

    fun formatSequence(keys: List<Int>): String {
        if (keys.isEmpty()) return "Aucune séquence"
        return keys.joinToString("  ·  ") {
            if (it == KeyEvent.KEYCODE_VOLUME_UP) "Vol +" else "Vol −"
        }
    }

    fun startPattern(prefs: SharedPreferences): List<Int> {
        return when (prefs.getString("volume_up_action", "off")) {
            "single" -> listOf(KeyEvent.KEYCODE_VOLUME_UP)
            "double", "up_double" -> listOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_UP)
            "up_triple" -> listOf(
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_VOLUME_UP
            )
            "custom" -> parseCustom(prefs.getString("volume_up_custom", ""))
            else -> emptyList()
        }
    }

    fun stopPattern(prefs: SharedPreferences): List<Int> {
        val action = prefs.getString("volume_action", "off") ?: "off"
        if (action == "off") return emptyList()
        return when (prefs.getString("volume_stop_mode", "down_double")) {
            "down_triple" -> listOf(
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_DOWN
            )
            "custom" -> parseCustom(prefs.getString("volume_stop_custom", ""))
            else -> listOf(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)
        }
    }

    class SequenceTracker(private val windowMs: Long = 850L) {
        private val history = ArrayDeque<Int>()
        private var lastTime = 0L
        private var consumeReleaseKey = 0

        fun reset() {
            history.clear()
            lastTime = 0L
            consumeReleaseKey = 0
        }

        fun onKeyEvent(event: KeyEvent, pattern: List<Int>, onMatch: () -> Unit): Boolean {
            val code = event.keyCode
            if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
                return false
            }
            if (event.action == KeyEvent.ACTION_UP && consumeReleaseKey == code) {
                consumeReleaseKey = 0
                return true
            }
            if (pattern.isEmpty()) {
                history.clear()
                return false
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastTime > windowMs) {
                    history.clear()
                }
                lastTime = now
                history.addLast(code)
                while (history.size > pattern.size) {
                    history.removeFirst()
                }
                if (history.size == pattern.size && history.toList() == pattern) {
                    history.clear()
                    consumeReleaseKey = code
                    onMatch()
                    return true
                }
            }
            return false
        }
    }
}
