package com.questcast.app.control

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running in the ADB shell (UID 2000) process.
 * Injects MotionEvent / KeyEvent directly through InputManager.injectInputEvent via reflection
 * (with setDisplayId support and smooth interpolated swipes), falling back to the `input` CLI
 * only if reflection is unavailable. Also manages shell-backed VirtualDisplays for single-app handoff.
 */
class ShizukuShellService : IShizukuShellService.Stub {

    private val serviceContext: Context?
    private val virtualDisplays = ConcurrentHashMap<Int, VirtualDisplay>()

    @Volatile
    private var lastErrorMessage: String = ""

    @Volatile
    private var cachedInputManager: Any? = null

    @Volatile
    private var cachedInjectMethod: Method? = null

    @Volatile
    private var cachedSetDisplayIdMethod: Method? = null

    @Volatile
    private var reflectionUnavailable: Boolean = false

    constructor() {
        this.serviceContext = null
    }

    @Suppress("unused")
    constructor(context: Context) {
        this.serviceContext = context
    }

    override fun ping(): Boolean = true

    override fun getLastError(): String = lastErrorMessage

    private fun resolveInputInjector(): Pair<Any, Method>? {
        if (reflectionUnavailable) return null
        val existingIm = cachedInputManager
        val existingMethod = cachedInjectMethod
        if (existingIm != null && existingMethod != null) {
            return existingIm to existingMethod
        }
        return try {
            val im: Any? = try {
                // Android 14+ (API 34+): InputManagerGlobal.getInstance()
                val globalCls = Class.forName("android.hardware.input.InputManagerGlobal")
                globalCls.getMethod("getInstance").invoke(null)
            } catch (_: Throwable) {
                try {
                    // Android 10-13: InputManager.getInstance()
                    InputManager::class.java.getMethod("getInstance").invoke(null)
                } catch (_: Throwable) {
                    serviceContext?.getSystemService(Context.INPUT_SERVICE)
                }
            }
            if (im == null) {
                reflectionUnavailable = true
                return null
            }
            val method = im.javaClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            cachedInputManager = im
            cachedInjectMethod = method
            if (cachedSetDisplayIdMethod == null) {
                cachedSetDisplayIdMethod = try {
                    InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
                } catch (_: Throwable) {
                    null
                }
            }
            im to method
        } catch (t: Throwable) {
            Log.w(TAG, "InputManager reflection unavailable, will fall back to input CLI: ${t.message}")
            reflectionUnavailable = true
            null
        }
    }

    private fun applyDisplayId(event: InputEvent, displayId: Int) {
        if (displayId <= Display.DEFAULT_DISPLAY) return
        try {
            val m = cachedSetDisplayIdMethod ?: InputEvent::class.java
                .getMethod("setDisplayId", Int::class.javaPrimitiveType)
                .also { cachedSetDisplayIdMethod = it }
            m.invoke(event, displayId)
        } catch (t: Throwable) {
            Log.w(TAG, "setDisplayId($displayId) failed: ${t.message}")
        }
    }

    private enum class InjectOutcome { OK, SECURITY_DENIED, TRANSIENT_REJECTED, REFLECTION_FAILED }

    private fun injectEventDirect(event: InputEvent, mode: Int): InjectOutcome {
        val pair = resolveInputInjector() ?: return InjectOutcome.REFLECTION_FAILED
        return try {
            val res = pair.second.invoke(pair.first, event, mode) as? Boolean ?: false
            if (res) {
                InjectOutcome.OK
            } else {
                lastErrorMessage = "InputManager.injectInputEvent returned false (transient)"
                InjectOutcome.TRANSIENT_REJECTED
            }
        } catch (ite: InvocationTargetException) {
            val cause = ite.targetException ?: ite
            if (cause is SecurityException) {
                lastErrorMessage = cause.message ?: "INJECT_EVENTS permission denied"
                Log.w(TAG, "injectInputEvent SecurityException: $lastErrorMessage")
                InjectOutcome.SECURITY_DENIED
            } else {
                lastErrorMessage = "${cause.javaClass.simpleName}: ${cause.message}"
                Log.w(TAG, "injectInputEvent error: $lastErrorMessage")
                InjectOutcome.REFLECTION_FAILED
            }
        } catch (se: SecurityException) {
            lastErrorMessage = se.message ?: "INJECT_EVENTS permission denied"
            Log.w(TAG, "injectInputEvent SecurityException: $lastErrorMessage")
            InjectOutcome.SECURITY_DENIED
        } catch (t: Throwable) {
            lastErrorMessage = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "injectInputEvent reflection failure: $lastErrorMessage")
            InjectOutcome.REFLECTION_FAILED
        }
    }

    override fun injectTap(x: Int, y: Int, durationMs: Long, displayId: Int): Boolean {
        lastErrorMessage = ""
        val holdMs = durationMs.coerceIn(20L, 3000L)
        val downTime = SystemClock.uptimeMillis()
        val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
            applyDisplayId(this, displayId)
        }
        val downOutcome = try {
            injectEventDirect(downEvent, INJECT_MODE_WAIT_FOR_FINISH)
        } finally {
            downEvent.recycle()
        }

        if (downOutcome == InjectOutcome.OK) {
            try {
                Thread.sleep(holdMs)
            } catch (_: InterruptedException) {
            }
            val upEvent = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
                applyDisplayId(this, displayId)
            }
            return try {
                injectEventDirect(upEvent, INJECT_MODE_WAIT_FOR_FINISH) == InjectOutcome.OK
            } finally {
                upEvent.recycle()
            }
        }
        if (downOutcome == InjectOutcome.SECURITY_DENIED) {
            return false
        }

        // Reflection unavailable -> fallback to `input` CLI
        val args = mutableListOf("input")
        if (displayId > Display.DEFAULT_DISPLAY) {
            args.add("-d")
            args.add(displayId.toString())
        }
        if (durationMs > 120L) {
            args.add("swipe")
            args.add(x.toString())
            args.add(y.toString())
            args.add(x.toString())
            args.add(y.toString())
            args.add(durationMs.coerceIn(120L, 3000L).toString())
        } else {
            args.add("tap")
            args.add(x.toString())
            args.add(y.toString())
        }
        return runDirectArgs(args)
    }

    override fun injectSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, displayId: Int): Boolean {
        lastErrorMessage = ""
        val totalMs = durationMs.coerceIn(60L, 3000L)
        val steps = (totalMs / 16L).toInt().coerceIn(5, 60)
        val stepDelayMs = (totalMs / steps).coerceAtLeast(8L)
        val downTime = SystemClock.uptimeMillis()

        val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1.toFloat(), y1.toFloat(), 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
            applyDisplayId(this, displayId)
        }
        val downOutcome = try {
            injectEventDirect(downEvent, INJECT_MODE_WAIT_FOR_FINISH)
        } finally {
            downEvent.recycle()
        }

        if (downOutcome == InjectOutcome.OK) {
            for (i in 1 until steps) {
                try {
                    Thread.sleep(stepDelayMs)
                } catch (_: InterruptedException) {
                    break
                }
                val alpha = i.toFloat() / steps.toFloat()
                val cx = x1 + (x2 - x1) * alpha
                val cy = y1 + (y2 - y1) * alpha
                val moveEvent = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                    applyDisplayId(this, displayId)
                }
                try {
                    injectEventDirect(moveEvent, INJECT_MODE_ASYNC)
                } finally {
                    moveEvent.recycle()
                }
            }
            try {
                Thread.sleep(stepDelayMs)
            } catch (_: InterruptedException) {
            }
            val upEvent = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2.toFloat(), y2.toFloat(), 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
                applyDisplayId(this, displayId)
            }
            return try {
                injectEventDirect(upEvent, INJECT_MODE_WAIT_FOR_FINISH) == InjectOutcome.OK
            } finally {
                upEvent.recycle()
            }
        }
        if (downOutcome == InjectOutcome.SECURITY_DENIED) {
            return false
        }

        // Reflection unavailable -> fallback to `input` CLI
        val args = mutableListOf("input")
        if (displayId > Display.DEFAULT_DISPLAY) {
            args.add("-d")
            args.add(displayId.toString())
        }
        args.add("swipe")
        args.add(x1.toString())
        args.add(y1.toString())
        args.add(x2.toString())
        args.add(y2.toString())
        args.add(totalMs.toString())
        return runDirectArgs(args)
    }

    override fun injectKeyEvent(keyCode: Int, displayId: Int): Boolean {
        lastErrorMessage = ""
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(
            now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        ).also { applyDisplayId(it, displayId) }

        val downOutcome = injectEventDirect(down, INJECT_MODE_WAIT_FOR_FINISH)
        if (downOutcome == InjectOutcome.OK) {
            val up = KeyEvent(
                now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            ).also { applyDisplayId(it, displayId) }
            return injectEventDirect(up, INJECT_MODE_WAIT_FOR_FINISH) == InjectOutcome.OK
        }
        if (downOutcome == InjectOutcome.SECURITY_DENIED) {
            return false
        }

        // Reflection unavailable -> fallback to `input` CLI
        val args = mutableListOf("input")
        if (displayId > Display.DEFAULT_DISPLAY) {
            args.add("-d")
            args.add(displayId.toString())
        }
        args.add("keyevent")
        args.add(keyCode.toString())
        return runDirectArgs(args)
    }

    override fun injectText(text: String?, displayId: Int): Boolean {
        lastErrorMessage = ""
        if (text.isNullOrEmpty()) return true
        // Printable ASCII: try fast KeyCharacterMap KeyEvent injection first; fallback to `input text`.
        val isAsciiPrintable = text.all { it.code in 32..126 }
        if (isAsciiPrintable) {
            val kcm = try {
                KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
            } catch (_: Throwable) {
                null
            }
            val events = kcm?.getEvents(text.toCharArray())
            if (events != null && events.isNotEmpty() && !reflectionUnavailable) {
                var allOk = true
                for (rawEv in events) {
                    val now = SystemClock.uptimeMillis()
                    val ev = KeyEvent.changeTimeRepeat(rawEv, now, 0).apply {
                        source = InputDevice.SOURCE_KEYBOARD
                        applyDisplayId(this, displayId)
                    }
                    when (injectEventDirect(ev, INJECT_MODE_WAIT_FOR_FINISH)) {
                        InjectOutcome.OK -> {}
                        InjectOutcome.SECURITY_DENIED -> return false
                        InjectOutcome.TRANSIENT_REJECTED,
                        InjectOutcome.REFLECTION_FAILED -> {
                            allOk = false
                            break
                        }
                    }
                }
                if (allOk) return true
            }

            val encoded = text.replace(" ", "%s")
            val args = mutableListOf("input")
            if (displayId > Display.DEFAULT_DISPLAY) {
                args.add("-d")
                args.add(displayId.toString())
            }
            args.add("text")
            args.add(encoded)
            return runDirectArgs(args)
        }
        // Non-ASCII (e.g. Chinese): caller places text on clipboard temporarily and we send KEYCODE_PASTE.
        return injectKeyEvent(KEYCODE_PASTE, displayId)
    }

    @SuppressLint("WrongConstant")
    override fun createVirtualDisplay(
        name: String?,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?
    ): Int {
        val ctx = serviceContext ?: return -1
        val surf = surface ?: return -1
        // Shizuku UserService executes as UID 2000 (com.android.shell), whereas Shizuku's
        // injected Context carries the host app's packageName. Android's DisplayManagerService
        // enforces `packageName must match the calling uid`, so resolve DisplayManager from a
        // com.android.shell package context.
        val shellCtx = try {
            ctx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
        } catch (t: Throwable) {
            Log.w(TAG, "createPackageContext(com.android.shell) failed, falling back to serviceContext: ${t.message}")
            ctx
        }
        val dm = shellCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return -1
        val safeName = name?.takeIf { it.isNotBlank() } ?: "QuestLinkCast-SingleApp"
        val safeW = width.coerceAtLeast(240)
        val safeH = height.coerceAtLeast(240)
        val safeDpi = dpi.coerceIn(120, 640)

        val flagCandidates = intArrayOf(
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH or
                VIRTUAL_DISPLAY_FLAG_TRUSTED,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        )

        for (flags in flagCandidates) {
            try {
                val vd = dm.createVirtualDisplay(safeName, safeW, safeH, safeDpi, surf, flags)
                val displayId = vd?.display?.displayId ?: -1
                if (vd != null && displayId > Display.DEFAULT_DISPLAY) {
                    virtualDisplays[displayId] = vd
                    Log.i(TAG, "Created shell VirtualDisplay #$displayId (${safeW}x${safeH}@${safeDpi}dpi, flags=0x${Integer.toHexString(flags)})")
                    return displayId
                } else {
                    vd?.release()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "createVirtualDisplay flags=0x${Integer.toHexString(flags)} failed: ${t.message}")
            }
        }
        return -1
    }

    override fun releaseVirtualDisplay(displayId: Int) {
        val vd = virtualDisplays.remove(displayId)
        try {
            vd?.release()
        } catch (_: Throwable) {
        }
    }

    override fun launchAppOnDisplay(packageName: String?, activityClass: String?, displayId: Int): Boolean {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || displayId <= Display.DEFAULT_DISPLAY) return false
        val cls = activityClass?.trim().orEmpty()
        val args = mutableListOf("am", "start", "--display", displayId.toString())
        if (cls.isNotEmpty()) {
            val component = if (cls.contains("/")) cls else "$pkg/$cls"
            args.add("-n")
            args.add(component)
        } else {
            args.add("-a")
            args.add("android.intent.action.MAIN")
            args.add("-c")
            args.add("android.intent.category.LAUNCHER")
            args.add(pkg)
        }
        return runDirectArgs(args)
    }

    override fun destroy() {
        for ((_, vd) in virtualDisplays) {
            try {
                vd.release()
            } catch (_: Throwable) {
            }
        }
        virtualDisplays.clear()
        exitProcess(0)
    }

    private fun runDirectArgs(args: List<String>): Boolean {
        return try {
            val proc = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }.trim()
            val finished = proc.waitFor(5L, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                lastErrorMessage = "Command timed out: ${args.firstOrNull().orEmpty()}"
                return false
            }
            val ok = proc.exitValue() == 0
            if (!ok && out.isNotEmpty()) {
                lastErrorMessage = out.take(240)
            }
            ok
        } catch (t: Throwable) {
            lastErrorMessage = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "Command failed (${args.joinToString(" ")}): $lastErrorMessage")
            false
        }
    }

    companion object {
        private const val TAG = "ShizukuShellService"
        private const val KEYCODE_PASTE = 279
        private const val INJECT_MODE_ASYNC = 0
        private const val INJECT_MODE_WAIT_FOR_FINISH = 2
        private const val VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
    }
}
