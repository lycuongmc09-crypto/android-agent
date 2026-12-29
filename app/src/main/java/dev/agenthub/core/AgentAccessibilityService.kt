package dev.agenthub.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AgentAccessibilityService : AccessibilityService(), DeviceFacade {

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        private const val MAX_DEPTH = 32
        private const val MAX_NODES = 2000
        private const val GESTURE_TIMEOUT_MS = 1500L
    }

    private val gestureLock = Any()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var lastEventTimeMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.let { lastEventTimeMs = it.eventTime }
    }

    override fun onInterrupt() {
        // No-op by contract.
    }

    // ── Tree ────────────────────────────────────────────────────────────────

    override fun dumpTree(): WindowInfo {
        val root = activeRoot() ?: return WindowInfo()
        try {
            val ui = root.toUiNode(depth = 0, budget = intArrayOf(MAX_NODES))
            return WindowInfo(
                packageName = ui.packageName,
                className = ui.className,
                title = "", // AccessibilityWindowInfo has no title below API 30 window titles
                bounds = ui.bounds,
                nodes = listOf(ui)
            )
        } finally {
            root.recycle()
        }
    }

    override fun find(query: FindQuery): List<UiNode> {
        val root = dumpTree().nodes.firstOrNull() ?: return emptyList()
        return findInTree(root, query)
    }

    private fun activeRoot(): AccessibilityNodeInfo? {
        rootInActiveWindow?.let { return it }
        for (w in (windows ?: emptyList())) {
            if (w.isActive) w.root?.let { return it }
        }
        return null
    }

    private fun AccessibilityNodeInfo.toUiNode(depth: Int, budget: IntArray): UiNode {
        if (budget[0] <= 0) return UiNode(bounds = RectI(0, 0, 0, 0))
        budget[0]--

        val r = Rect()
        getBoundsInScreen(r)
        val boundsEmpty = r.isEmpty
        val uiBounds = RectI(r.left, r.top, r.right, r.bottom)

        val children = ArrayList<UiNode>()
        if (depth < MAX_DEPTH) {
            val count = childCount
            for (i in 0 until count) {
                if (budget[0] <= 0) break
                val child = getChild(i) ?: continue
                try {
                    children.add(child.toUiNode(depth + 1, budget))
                } finally {
                    child.recycle()
                }
            }
        }

        return UiNode(
            bounds = uiBounds,
            text = text?.toString() ?: "",
            contentDesc = contentDescription?.toString() ?: "",
            resourceId = viewIdResourceName ?: "",
            className = className?.toString() ?: "",
            packageName = packageName?.toString() ?: "",
            clickable = isClickable,
            longClickable = isLongClickable,
            scrollable = isScrollable,
            editable = isEditable,
            visible = isVisibleToUser && !boundsEmpty,
            enabled = isEnabled,
            children = children
        )
    }

    // ── Status ──────────────────────────────────────────────────────────────

    @Suppress("DEPRECATION")
    override fun status(): DeviceStatus {
        var width = 0
        var height = 0
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val display = wm?.defaultDisplay
            if (display != null) {
                val p = Point()
                display.getRealSize(p)
                width = p.x
                height = p.y
            }
        } catch (_: Exception) {
            // fall through to metrics below
        }
        if (width <= 0 || height <= 0) {
            val m = resources.displayMetrics
            width = m.widthPixels
            height = m.heightPixels
        }

        var batteryPercent = -1
        var charging = false
        try {
            val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) {
                val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) batteryPercent = (level * 100L / scale).toInt()
                val st = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = st == BatteryManager.BATTERY_STATUS_CHARGING ||
                    st == BatteryManager.BATTERY_STATUS_FULL
            }
        } catch (_: Exception) {
            // battery unknown: keep -1 / false
        }

        var fgPackage = ""
        var fgClass = ""
        var root: AccessibilityNodeInfo? = null
        try {
            root = rootInActiveWindow
            fgPackage = root?.packageName?.toString() ?: ""
            fgClass = root?.className?.toString() ?: ""
        } catch (_: Exception) {
            // keep empty
        } finally {
            root?.recycle()
        }

        return DeviceStatus(
            accessibilityOn = instance != null,
            // shizuku* left at defaults here; dispatcher merges real Shizuku state.
            screenWidth = width,
            screenHeight = height,
            density = resources.displayMetrics.density,
            foregroundPackage = fgPackage,
            foregroundClass = fgClass,
            batteryPercent = batteryPercent,
            isCharging = charging,
            sdkInt = Build.VERSION.SDK_INT,
            serverPort = Limits.PORT_DEFAULT,
            uptimeMs = SystemClock.uptimeMillis()
        )
    }

    // ── Gestures (DeviceFacade is non-suspend: block on a latch) ─────────────

    override fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val strokes = listOf(GestureDescription.StrokeDescription(path, 0L, 100L))
        return dispatchStrokes(strokes, GESTURE_TIMEOUT_MS)
    }

    override fun longPress(x: Float, y: Float, durationMs: Long): Boolean {
        val dur = durationMs.coerceAtLeast(500L)
        val path = Path().apply { moveTo(x, y) }
        val strokes = listOf(GestureDescription.StrokeDescription(path, 0L, dur))
        return dispatchStrokes(strokes, maxOf(GESTURE_TIMEOUT_MS, dur + GESTURE_TIMEOUT_MS))
    }

    override fun doubleTap(x: Float, y: Float): Boolean {
        val p1 = Path().apply { moveTo(x, y) }
        val p2 = Path().apply { moveTo(x, y) }
        // 100ms stroke, then 120ms gap before second stroke starts.
        val strokes = listOf(
            GestureDescription.StrokeDescription(p1, 0L, 100L),
            GestureDescription.StrokeDescription(p2, 220L, 100L)
        )
        return dispatchStrokes(strokes, GESTURE_TIMEOUT_MS + 320L)
    }

    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val dur = durationMs.coerceIn(50L, 10_000L)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val strokes = listOf(GestureDescription.StrokeDescription(path, 0L, dur))
        return dispatchStrokes(strokes, maxOf(GESTURE_TIMEOUT_MS, dur + GESTURE_TIMEOUT_MS))
    }

    private fun dispatchStrokes(strokes: List<GestureDescription.StrokeDescription>, timeoutMs: Long): Boolean {
        val builder = GestureDescription.Builder()
        for (s in strokes) builder.addStroke(s)
        val gesture = builder.build()
        synchronized(gestureLock) {
            val latch = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            val callback = object : GestureDescription.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    ok.set(false)
                    latch.countDown()
                }
            }
            val accepted = try {
                dispatchGesture(gesture, callback, mainHandler)
            } catch (_: Exception) {
                false
            }
            if (!accepted) return false
            return try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS) && ok.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
    }

    // ── Text ────────────────────────────────────────────────────────────────

    override fun typeText(text: String): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return try {
            if (!node.isEditable) {
                false
            } else {
                setText(node, text)
            }
        } finally {
            node.recycle()
        }
    }

    override fun setTextOnFocused(text: String): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: return false
        return try {
            // Try even when the focused node is not labelled editable.
            setText(node, text)
        } finally {
            node.recycle()
        }
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            false
        }
    }

    // ── Keys / global actions ───────────────────────────────────────────────
    // AccessibilityService exposes no raw KeyEvent injection (that needs
    // root/Shizuku input). Numeric keycodes therefore return false; named
    // keys map to global actions or focused-node actions below.

    override fun key(code: String): Boolean {
        val name = normalizeName(code)
        globalActionCode(name)?.let { return performGlobal(it) }
        return when (name) {
            "ENTER", "DPAD_CENTER" -> clickFocused()
            "ESCAPE" -> performGlobal(AccessibilityService.GLOBAL_ACTION_BACK)
            "DPAD_UP" -> moveFocus(name)
            "DPAD_DOWN" -> moveFocus(name)
            "DPAD_LEFT" -> moveFocus(name)
            "DPAD_RIGHT" -> moveFocus(name)
            else -> false // includes numeric keycode strings: no injection API here
        }
    }

    override fun globalAction(name: String): Boolean {
        val code = globalActionCode(normalizeName(name)) ?: return false
        return performGlobal(code)
    }

    private fun normalizeName(raw: String): String =
        raw.trim().uppercase().removePrefix("GLOBAL_ACTION_")

    private fun performGlobal(code: Int): Boolean = try {
        performGlobalAction(code)
    } catch (_: Exception) {
        false
    }

    /** Global-action code for a normalized name, or null if not a global action. */
    private fun globalActionCode(name: String): Int? = when (name) {
        "BACK" -> AccessibilityService.GLOBAL_ACTION_BACK
        "HOME" -> AccessibilityService.GLOBAL_ACTION_HOME
        "RECENTS", "RECENT_APPS" -> AccessibilityService.GLOBAL_ACTION_RECENTS
        "NOTIFICATIONS", "NOTIFICATION_SHADE" ->
            AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
        "QUICK_SETTINGS" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
        "POWER_DIALOG" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
        "SPLIT_SCREEN" -> AccessibilityService.GLOBAL_ACTION_SPLIT_SCREEN
        // GLOBAL_ACTION_LOCK_SCREEN requires API 28.
        "LOCK_SCREEN" ->
            if (Build.VERSION.SDK_INT >= 28) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN else null
        // GLOBAL_ACTION_TAKE_SCREENSHOT requires API 30.
        "TAKE_SCREENSHOT" ->
            if (Build.VERSION.SDK_INT >= 30) AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT else null
        else -> null
    }

    private fun clickFocused(): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: return false
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {
            false
        } finally {
            node.recycle()
        }
    }

    /** Best-effort DPAD movement: granularity action on the focused node. */
    private fun moveFocus(name: String): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        return try {
            val granularity = when (name) {
                "DPAD_UP", "DPAD_DOWN" -> AccessibilityNodeInfo.MOVEMENT_GRANULARITY_LINE
                else -> AccessibilityNodeInfo.MOVEMENT_GRANULARITY_CHARACTER
            }
            val args = Bundle().apply {
                putInt(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT,
                    granularity
                )
            }
            val action = when (name) {
                "DPAD_UP", "DPAD_LEFT" ->
                    AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY
                else -> AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY
            }
            node.performAction(action, args)
        } catch (_: Exception) {
            false
        } finally {
            node.recycle()
        }
    }

    // ── Launch ──────────────────────────────────────────────────────────────

    override fun launch(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val intent = try {
            packageManager.getLaunchIntentForPackage(packageName)
        } catch (_: Exception) {
            null
        } ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
