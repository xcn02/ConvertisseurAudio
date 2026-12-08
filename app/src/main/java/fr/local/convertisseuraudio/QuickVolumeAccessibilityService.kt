package fr.local.convertisseuraudio

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

class QuickVolumeAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var connected = false
    }

    private val startTracker = VolumeShortcuts.SequenceTracker()
    private val stopTracker = VolumeShortcuts.SequenceTracker()

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        connected = false
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (MainActivity.isForeground) return false
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val state = RecorderService.state

        if (state == "idle") {
            stopTracker.reset()
            val pattern = VolumeShortcuts.startPattern(prefs)
            return startTracker.onKeyEvent(event, pattern) {
                triggerQuickStart(prefs.getBoolean("quick_start_background", true))
            }
        }

        if (state == "recording" || state == "paused") {
            startTracker.reset()
            val pattern = VolumeShortcuts.stopPattern(prefs)
            val volDownAction = prefs.getString("volume_action", "off") ?: "off"
            return stopTracker.onKeyEvent(event, pattern) {
                val action = when (volDownAction) {
                    "stop_exit" -> RecorderService.ACTION_STOP_EXIT
                    "stop_home" -> RecorderService.ACTION_STOP_HOME
                    else -> RecorderService.ACTION_STOP
                }
                startService(Intent(this, RecorderService::class.java).setAction(action))
            }
        }

        return false
    }

    private fun triggerQuickStart(discreetBackground: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_QUICK_RECORD
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            putExtra("discreet_background", discreetBackground)
        }
        startActivity(intent)
    }
}
