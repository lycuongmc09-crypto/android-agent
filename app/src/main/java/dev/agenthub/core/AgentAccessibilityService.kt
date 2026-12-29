package dev.agenthub.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class AgentAccessibilityService : AccessibilityService(), DeviceFacade {

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        private const val MAX_DEPTH = 32
        private const val MAX_NODES = 2000
        private const val GESTURE_TIMEOUT_MS = 1500L
        private const val TAG = "AgentHubSvc"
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
            val callback = object : AccessibilityService.GestureResultCallback() {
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

    @Suppress("DEPRECATION")
    override fun launch(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val pm = packageManager
        val launchIntent = try {
            pm.getLaunchIntentForPackage(packageName)
        } catch (_: Exception) {
            null
        }
        if (launchIntent != null) {
            return tryStartActivity(launchIntent)
        }
        val mainLauncher = Intent(Intent.ACTION_MAIN)
            .setPackage(packageName)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            pm.queryIntentActivities(mainLauncher, 0)
        } catch (_: Exception) {
            null
        }
        val firstResolved = resolved?.firstOrNull()
        if (firstResolved != null) {
            val component = try {
                firstResolved.activityInfo?.name?.let { ComponentName(packageName, it) }
            } catch (_: Exception) {
                null
            }
            if (component != null) {
                val explicit = Intent(Intent.ACTION_MAIN)
                    .setComponent(component)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                if (tryStartActivity(explicit)) return true
            }
            if (tryStartActivity(mainLauncher)) return true
        }
        val info = try {
            pm.getPackageInfo(packageName, android.content.pm.PackageManager.GET_ACTIVITIES)
        } catch (_: Exception) {
            null
        }
        val activities = info?.activities
        if (!activities.isNullOrEmpty()) {
            for (activity in activities) {
                val componentName = activity?.name ?: continue
                val component = ComponentName(packageName, componentName)
                val explicit = Intent(Intent.ACTION_MAIN)
                    .setComponent(component)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                if (tryStartActivity(explicit)) return true
            }
        }
        return false
    }

    private fun tryStartActivity(intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun clickNode(query: FindQuery): Boolean = clickNodeResult(query).first

    fun scrollNode(query: FindQuery, forward: Boolean = true, steps: Int = 1): Boolean {
        if (Build.VERSION.SDK_INT < 21) return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        if (steps <= 0) return false
        val candidates = ArrayList<AccessibilityNodeInfo>()
        val root = try {
            activeRoot()
        } catch (_: Exception) {
            null
        } ?: return false
        val target = findScrollable(root, query, candidates)
        var ok = false
        try {
            if (target != null) {
                var i = 0
                while (i < steps) {
                    ok = try {
                        target.performAction(action) || ok
                    } catch (_: Exception) {
                        ok
                    }
                    i++
                }
            }
        } finally {
            for (node in candidates) {
                if (node === root) continue
                try {
                    node.recycle()
                } catch (_: Exception) {
                }
            }
            try {
                root.recycle()
            } catch (_: Exception) {
            }
        }
        return ok
    }

    fun scrollToText(text: String, maxSwipes: Int = 8): Boolean {
        if (text.isBlank()) return false
        val query = FindQuery(textContains = text)
        for (attempt in 0..maxSwipes) {
            val found = try {
                find(query).isNotEmpty()
            } catch (_: Exception) {
                false
            }
            if (found) return true
            if (attempt >= maxSwipes) break
            val metrics = resources.displayMetrics
            val cx = metrics.widthPixels / 2f
            val fromY = metrics.heightPixels * 0.8f
            val toY = metrics.heightPixels * 0.2f
            if (!swipe(cx, fromY, cx, toY, 300L)) return false
        }
        return false
    }

    fun pinch(cx: Float, cy: Float, scale: Float, durationMs: Long = 300L): Boolean {
        if (scale.isNaN() || scale.isInfinite() || scale <= 0f || scale == 1f) return false
        val dur = durationMs.coerceIn(50L, 10_000L)
        val halfStart = 50f
        val delta = 100f * kotlin.math.abs(scale - 1f)
        val halfEnd = if (scale > 1f) halfStart + delta else (halfStart - delta).coerceAtLeast(1f)
        val leftEnd = Path().apply {
            moveTo(cx - halfStart, cy)
            lineTo(cx - halfEnd, cy)
        }
        val rightEnd = Path().apply {
            moveTo(cx + halfStart, cy)
            lineTo(cx + halfEnd, cy)
        }
        val strokes = listOf(
            GestureDescription.StrokeDescription(leftEnd, 0L, dur, false),
            GestureDescription.StrokeDescription(rightEnd, 0L, dur, false)
        )
        return dispatchStrokes(strokes, maxOf(GESTURE_TIMEOUT_MS, dur + GESTURE_TIMEOUT_MS))
    }

    fun drag(x1: Float, y1: Float, x2: Float, y2: Float, holdMs: Long = 600L, moveMs: Long = 400L): Boolean {
        val hold = holdMs.coerceIn(0L, 10_000L)
        val move = moveMs.coerceIn(50L, 10_000L)
        val total = (hold + move).coerceIn(50L, 20_000L)
        val holdPath = Path().apply { moveTo(x1, y1) }
        val movePath = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val builder = GestureDescription.Builder()
        builder.addStroke(
            GestureDescription.StrokeDescription(holdPath, 0L, hold.coerceAtLeast(1L), true)
        )
        builder.addStroke(
            GestureDescription.StrokeDescription(movePath, hold, move, false)
        )
        val gesture = try {
            builder.build()
        } catch (_: Exception) {
            return false
        }
        synchronized(gestureLock) {
            val latch = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            val callback = object : AccessibilityService.GestureResultCallback() {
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
                latch.await(total + GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS) && ok.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
    }

    fun waitUntilText(text: String, timeoutMs: Long, pollMs: Long = 200L): Boolean {
        if (text.isBlank()) return false
        val deadline = SystemClock.uptimeMillis() + timeoutMs.coerceAtLeast(0L)
        val query = FindQuery(textContains = text)
        while (true) {
            val found = try {
                find(query).isNotEmpty()
            } catch (_: Exception) {
                false
            }
            if (found) return true
            val now = SystemClock.uptimeMillis()
            if (now >= deadline) return false
            val sleepMs = minOf(pollMs.coerceAtLeast(1L), deadline - now)
            if (sleepMs <= 0L) return false
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    fun waitUntilPackage(pkg: String, timeoutMs: Long, pollMs: Long = 200L): Boolean {
        if (pkg.isBlank()) return false
        val deadline = SystemClock.uptimeMillis() + timeoutMs.coerceAtLeast(0L)
        while (true) {
            val current = try {
                status().foregroundPackage
            } catch (_: Exception) {
                ""
            }
            if (current == pkg) return true
            val now = SystemClock.uptimeMillis()
            if (now >= deadline) return false
            val sleepMs = minOf(pollMs.coerceAtLeast(1L), deadline - now)
            if (sleepMs <= 0L) return false
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    override fun clickNodeResult(query: FindQuery): Pair<Boolean, UiNode?> {
        val root = dumpTree().nodes.firstOrNull() ?: return false to null
        val matches = collectWithAncestor(root, query)
        if (matches.isEmpty()) return false to null
        val target = matches.firstOrNull { it.node.clickable || it.ancestorClickable }?.node
            ?: matches.first().node
        if (target.bounds.isEmpty()) return false to null
        val cx = target.bounds.centerX().toFloat()
        val cy = target.bounds.centerY().toFloat()
        val ok = tap(cx, cy)
        return if (ok) true to target else false to null
    }

    override fun scrollNode2(query: FindQuery, forward: Boolean, steps: Int): Boolean =
        scrollNode(query, forward, steps)

    override fun scrollToText2(text: String, maxSwipes: Int): Boolean =
        scrollToText(text, maxSwipes)

    override fun pinch2(cx: Float, cy: Float, scale: Float, durationMs: Long): Boolean =
        pinch(cx, cy, scale, durationMs)

    override fun drag2(x1: Float, y1: Float, x2: Float, y2: Float, holdMs: Long, moveMs: Long): Boolean =
        drag(x1, y1, x2, y2, holdMs, moveMs)

    override fun waitUntilText2(text: String, timeoutMs: Long, pollMs: Long): Boolean =
        waitUntilText(text, timeoutMs, pollMs)

    override fun waitUntilPackage2(pkg: String, timeoutMs: Long, pollMs: Long): Boolean =
        waitUntilPackage(pkg, timeoutMs, pollMs)

    override fun screenshotBytes(): ByteArray? {
        if (Build.VERSION.SDK_INT < 30) return null
        synchronized(gestureLock) {
            val latch = CountDownLatch(1)
            val resultRef = AtomicReference<AccessibilityService.ScreenshotResult?>()
            val failed = AtomicBoolean(false)
            val callback = object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    resultRef.set(result)
                    latch.countDown()
                }

                override fun onFailure(errorCode: Int) {
                    failed.set(true)
                    Log.w(TAG, "screenshotBytes failed errorCode=$errorCode")
                    latch.countDown()
                }
            }
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    Executor { command -> mainHandler.post(command) },
                    callback
                )
            } catch (e: Exception) {
                Log.w(TAG, "takeScreenshot threw", e)
                return null
            }
            val completed = try {
                latch.await(5L, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!completed || failed.get()) {
                if (!completed) Log.w(TAG, "screenshotBytes timed out after 5s")
                return null
            }
            val result = resultRef.get() ?: run {
                Log.w(TAG, "screenshotBytes no result")
                return null
            }
            val hardwareBuffer: HardwareBuffer = result.hardwareBuffer ?: run {
                Log.w(TAG, "screenshotBytes no hardwareBuffer")
                return null
            }
            var bmp: Bitmap? = null
            try {
                bmp = try {
                    Bitmap.wrapHardwareBuffer(hardwareBuffer, result.colorSpace)
                } catch (e: Exception) {
                    Log.w(TAG, "wrapHardwareBuffer failed", e)
                    null
                }
                val bitmap = bmp ?: run {
                    Log.w(TAG, "wrapHardwareBuffer returned null")
                    return null
                }
                val out = ByteArrayOutputStream()
                val compressed = try {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                } catch (e: Exception) {
                    Log.w(TAG, "screenshot compress failed", e)
                    false
                }
                if (!compressed) {
                    Log.w(TAG, "screenshot compress returned false")
                    return null
                }
                val bytes = out.toByteArray()
                if (bytes.size > Limits.MAX_SCREENSHOT_BYTES) {
                    Log.w(
                        TAG,
                        "screenshotBytes ${bytes.size} exceeds cap ${Limits.MAX_SCREENSHOT_BYTES}"
                    )
                    return null
                }
                return bytes
            } finally {
                try {
                    hardwareBuffer.close()
                } catch (_: Exception) {
                }
                try {
                    bmp?.recycle()
                } catch (_: Exception) {
                }
            }
        }
    }

    private data class MatchWithAncestor(val node: UiNode, val ancestorClickable: Boolean)

    private fun collectWithAncestor(root: UiNode, query: FindQuery): List<MatchWithAncestor> {
        val max = query.maxResults.coerceIn(1, Limits.MAX_FIND_RESULTS)
        val out = ArrayList<MatchWithAncestor>()
        fun walk(n: UiNode, parentClickable: Boolean, depth: Int) {
            if (out.size >= max || depth > MAX_DEPTH) return
            if (matchesQuery(n, query, parentClickable)) {
                out.add(MatchWithAncestor(n, parentClickable))
                if (out.size >= max) return
            }
            val pc = parentClickable || n.clickable
            for (c in n.children) walk(c, pc, depth + 1)
        }
        walk(root, false, 0)
        return out
    }

    private fun findScrollable(
        node: AccessibilityNodeInfo,
        query: FindQuery,
        visited: MutableList<AccessibilityNodeInfo>,
        parentClickable: Boolean = false,
        depth: Int = 0
    ): AccessibilityNodeInfo? {
        visited.add(node)
        if (depth > MAX_DEPTH || visited.size > MAX_NODES) return null
        val nodeText = node.text?.toString() ?: ""
        val nodeDesc = node.contentDescription?.toString() ?: ""
        val nodeId = node.viewIdResourceName ?: ""
        val nodeClass = node.className?.toString() ?: ""
        val asUi = UiNode(
            bounds = RectI(0, 0, 0, 0),
            text = nodeText,
            contentDesc = nodeDesc,
            resourceId = nodeId,
            className = nodeClass,
            clickable = node.isClickable,
            scrollable = node.isScrollable
        )
        val queryEmpty = query.text == null && query.textContains == null &&
            query.contentDesc == null && query.contentDescContains == null &&
            query.resourceId == null && query.resourceIdContains == null &&
            query.classNameContains == null && !query.clickableOnly
        val matches = if (queryEmpty) true else matchesQuery(asUi, query, parentClickable)
        if (node.isScrollable && matches) return node
        val childParentClickable = parentClickable || node.isClickable
        val count = try {
            node.childCount
        } catch (_: Exception) {
            0
        }
        for (i in 0 until count) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            } ?: continue
            val found = findScrollable(child, query, visited, childParentClickable, depth + 1)
            if (found != null) return found
        }
        return null
    }
}
