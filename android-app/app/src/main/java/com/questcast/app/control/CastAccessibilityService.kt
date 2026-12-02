package com.questcast.app.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.streaming.CastRuntime
import java.lang.ref.WeakReference

class CastAccessibilityService : AccessibilityService(), GestureExecutor {

    private fun logDiag(level: String, message: String, error: Throwable? = null) {
        try {
            if (error != null) {
                Log.w(TAG, "$message: ${error.javaClass.simpleName}: ${error.message}")
            } else if (level == "W") {
                Log.w(TAG, message)
            } else {
                Log.i(TAG, message)
            }
        } catch (_: Throwable) {
        }
        try {
            val detail = if (error != null) "$message (${error.javaClass.simpleName}: ${error.message})" else message
            CastRuntime.getInstance(applicationContext).diagnosticsLog.log("Control", detail)
        } catch (_: Throwable) {
        }
    }

    override fun onServiceConnected() {
        try {
            super.onServiceConnected()
            instanceRef = WeakReference(this)
            logDiag("I", "CastAccessibilityService connected")
            CastRuntime.getInstance(applicationContext).onAccessibilityStateChanged(true)
        } catch (t: Throwable) {
            logDiag("W", "onServiceConnected error", t)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            // We only use this service on demand when authorized remote control events arrive.
        } catch (t: Throwable) {
            logDiag("W", "onAccessibilityEvent error", t)
        }
    }

    override fun onInterrupt() {
        try {
            logDiag("W", "CastAccessibilityService interrupted")
        } catch (_: Throwable) {
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        try {
            if (instanceRef?.get() === this) {
                instanceRef = null
            }
            logDiag("I", "CastAccessibilityService unbound by system")
            CastRuntime.getInstance(applicationContext).onAccessibilityStateChanged(false)
        } catch (t: Throwable) {
            logDiag("W", "onUnbind error", t)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        try {
            if (instanceRef?.get() === this) {
                instanceRef = null
            }
            logDiag("I", "CastAccessibilityService destroyed")
            CastRuntime.getInstance(applicationContext).onAccessibilityStateChanged(false)
        } catch (t: Throwable) {
            logDiag("W", "onDestroy error", t)
        }
        try {
            super.onDestroy()
        } catch (_: Throwable) {
        }
    }

    override fun isReady(): Boolean = true

    private fun buildGestureCallback(label: String): GestureResultCallback {
        return object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                try {
                    Log.i(TAG, "Gesture completed: $label")
                    CastRuntime.getInstance(applicationContext).diagnosticsLog.log("Control", "Gesture onCompleted: $label")
                } catch (_: Throwable) {
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                try {
                    Log.w(TAG, "Gesture cancelled by OS: $label")
                    CastRuntime.getInstance(applicationContext).diagnosticsLog.log("Control", "Gesture onCancelled by OS: $label")
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun performTap(x: Float, y: Float, durationMs: Long): Boolean {
        return try {
            val dur = durationMs.coerceIn(20L, 250L)
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val label = "TAP(${x.toInt()},${y.toInt()},${dur}ms)"
            val accepted = dispatchGesture(gesture, buildGestureCallback(label), null)
            if (!accepted) {
                logDiag("W", "dispatchGesture returned false: $label")
            }
            accepted
        } catch (t: Throwable) {
            logDiag("W", "performTap(${x.toInt()},${y.toInt()}) threw", t)
            false
        }
    }

    override fun performLongPress(x: Float, y: Float, durationMs: Long): Boolean {
        return try {
            val dur = durationMs.coerceIn(500L, 3000L)
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val label = "LONG_PRESS(${x.toInt()},${y.toInt()},${dur}ms)"
            val accepted = dispatchGesture(gesture, buildGestureCallback(label), null)
            if (!accepted) {
                logDiag("W", "dispatchGesture returned false: $label")
            }
            accepted
        } catch (t: Throwable) {
            logDiag("W", "performLongPress(${x.toInt()},${y.toInt()}) threw", t)
            false
        }
    }

    override fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        return try {
            val dur = durationMs.coerceIn(60L, 2000L)
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val label = "SWIPE(${x1.toInt()},${y1.toInt()}->${x2.toInt()},${y2.toInt()},${dur}ms)"
            val accepted = dispatchGesture(gesture, buildGestureCallback(label), null)
            if (!accepted) {
                logDiag("W", "dispatchGesture returned false: $label")
            }
            accepted
        } catch (t: Throwable) {
            logDiag("W", "performSwipe threw", t)
            false
        }
    }

    override fun performKeyEvent(keyCode: String): Boolean {
        return try {
            when (keyCode) {
                CastProtocol.KeyCode.BACK,
                CastProtocol.KeyCode.ESC -> performGlobalAction(GLOBAL_ACTION_BACK)
                CastProtocol.KeyCode.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
                CastProtocol.KeyCode.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                CastProtocol.KeyCode.ENTER -> {
                    val focused = findFocusedNode()
                    if (focused != null) {
                        try {
                            focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        } finally {
                            try {
                                focused.recycle()
                            } catch (_: Throwable) {
                            }
                        }
                    } else {
                        false
                    }
                }
                else -> {
                    Log.d(TAG, "Unhandled keyCode: $keyCode")
                    false
                }
            }
        } catch (t: Throwable) {
            logDiag("W", "performKeyEvent($keyCode) threw", t)
            false
        }
    }

    override fun performTextInput(text: String): Boolean {
        return try {
            val focused = findFocusedNode()
            if (focused != null) {
                try {
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        return true
                    }
                    // Fallback: copy to clipboard and invoke ACTION_PASTE
                    copyToClipboard(text)
                    if (focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                        return true
                    }
                } finally {
                    try {
                        focused.recycle()
                    } catch (_: Throwable) {
                    }
                }
            } else {
                copyToClipboard(text)
            }
            false
        } catch (t: Throwable) {
            logDiag("W", "performTextInput threw", t)
            false
        }
    }

    private fun findFocusedNode(): AccessibilityNodeInfo? {
        return try {
            val root = rootInActiveWindow ?: return null
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        } catch (t: Throwable) {
            logDiag("W", "findFocusedNode threw", t)
            null
        }
    }

    private fun copyToClipboard(text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("QuestLinkCast", text))
        } catch (t: Throwable) {
            logDiag("W", "copyToClipboard threw", t)
        }
    }

    companion object {
        private const val TAG = "CastAccessibility"
        @Volatile
        private var instanceRef: WeakReference<CastAccessibilityService>? = null

        fun getActiveInstance(): CastAccessibilityService? = instanceRef?.get()

        fun isServiceActive(): Boolean = instanceRef?.get() != null

        fun isRunning(): Boolean = isServiceActive()

        fun isEnabledInSystemSettings(context: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                if (enabled.isBlank()) return false
                val pkg = context.packageName
                val shortName = CastAccessibilityService::class.java.simpleName
                val fullName = CastAccessibilityService::class.java.name
                enabled.split(':').any { component ->
                    val trimmed = component.trim()
                    (trimmed.contains(pkg, ignoreCase = true) || trimmed.contains("com.questcast.app", ignoreCase = true)) &&
                        (trimmed.contains(shortName, ignoreCase = true) || trimmed.contains(fullName, ignoreCase = true))
                }
            } catch (_: Throwable) {
                false
            }
        }
    }
}
