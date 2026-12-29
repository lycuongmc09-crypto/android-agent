package dev.agenthub.core

// ── Shared contract types (frozen v0). Pure Kotlin: no Android imports ──

data class RectI(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun width(): Int = right - left
    fun height(): Int = bottom - top
    fun centerX(): Int = (left + right) / 2
    fun centerY(): Int = (top + bottom) / 2
    fun isEmpty(): Boolean = right <= left || bottom <= top
}

data class UiNode(
    val bounds: RectI,
    val text: String = "",
    val contentDesc: String = "",
    val resourceId: String = "",
    val className: String = "",
    val packageName: String = "",
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val visible: Boolean = true,
    val enabled: Boolean = true,
    val children: List<UiNode> = emptyList()
)

data class WindowInfo(
    val packageName: String = "",
    val className: String = "",
    val title: String = "",
    val bounds: RectI = RectI(0, 0, 0, 0),
    val nodes: List<UiNode> = emptyList()
)

data class FindQuery(
    val text: String? = null,
    val textContains: String? = null,
    val contentDesc: String? = null,
    val contentDescContains: String? = null,
    val resourceId: String? = null,
    val resourceIdContains: String? = null,
    val classNameContains: String? = null,
    val clickableOnly: Boolean = false,
    val maxResults: Int = 20,
    val exact: Boolean = false
)

data class ActionResult(
    val ok: Boolean,
    val action: String,
    val message: String = "",
    val data: Map<String, String> = emptyMap(),
    val durationMs: Long = 0,
    /** Stable machine-readable failure class: "" on success,
     *  otherwise one of not_found | no_accessibility | bad_request |
     *  unsupported | timeout | shell_error | device_false | internal. */
    val errorKind: String = ""
)

data class ShellResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val timedOut: Boolean = false,
    val via: String = "local"
) {
    val ok: Boolean get() = exitCode == 0 && !timedOut
}

data class DeviceStatus(
    val accessibilityOn: Boolean = false,
    val shizukuAvailable: Boolean = false,
    val shizukuAuthorized: Boolean = false,
    val shizukuUid: Int = -1,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val density: Float = 0f,
    val foregroundPackage: String = "",
    val foregroundClass: String = "",
    val batteryPercent: Int = -1,
    val isCharging: Boolean = false,
    val sdkInt: Int = 0,
    val serverPort: Int = 8712,
    val uptimeMs: Long = 0
)

enum class RemoteAction {
    TAP, LONG_PRESS, DOUBLE_TAP, SWIPE, TYPE_TEXT, KEY,
    CLICK_TEXT, CLICK_DESC, CLICK_ID, FIND, DUMP, LAUNCH, PACKAGE,
    SHELL, SCREENSHOT_PATH, SCREENSHOT, WAIT, BATCH_OPEN, BATCH_CLOSE,
    GLOBAL, SET_TEXT, SCROLL_NODE, SCROLL_TO_TEXT, WAIT_UNTIL,
    PINCH, DRAG, STATUS
}

data class RemoteCommand(
    val action: RemoteAction,
    val x: Float = 0f,
    val y: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val durationMs: Long = 400,
    val text: String = "",
    val query: FindQuery? = null,
    val packageName: String = "",
    val className: String = "",
    val waitMs: Long = 0,
    val globalAction: String = "",
    val shellCommand: String = "",
    val shellTimeoutMs: Long = 15_000,
    val shellVia: String = "auto",
    val repeats: Int = 1
)

interface DeviceFacade {
    fun status(): DeviceStatus
    fun dumpTree(): WindowInfo
    fun find(query: FindQuery): List<UiNode>
    fun tap(x: Float, y: Float): Boolean
    fun longPress(x: Float, y: Float, durationMs: Long): Boolean
    fun doubleTap(x: Float, y: Float): Boolean
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean
    fun typeText(text: String): Boolean
    fun setTextOnFocused(text: String): Boolean
    fun key(code: String): Boolean
    fun globalAction(name: String): Boolean
    fun launch(packageName: String): Boolean
    // v0.3 extended ops (defaults keep FakeDevice in tests valid).
    fun clickNodeResult(query: FindQuery): Pair<Boolean, UiNode?> = false to null
    fun scrollNode2(query: FindQuery, forward: Boolean, steps: Int): Boolean = false
    fun scrollToText2(text: String, maxSwipes: Int): Boolean = false
    fun pinch2(cx: Float, cy: Float, scale: Float, durationMs: Long): Boolean = false
    fun drag2(x1: Float, y1: Float, x2: Float, y2: Float, holdMs: Long, moveMs: Long): Boolean = false
    fun waitUntilText2(text: String, timeoutMs: Long, pollMs: Long): Boolean = false
    fun waitUntilPackage2(pkg: String, timeoutMs: Long, pollMs: Long): Boolean = false
    fun screenshotBytes(): ByteArray? = null
}

interface ShellFacade {
    fun exec(command: String, timeoutMs: Long, via: String): ShellResult
}

object Limits {
    const val PORT_DEFAULT = 8712
    const val MAX_BODY_BYTES = 256 * 1024
    const val MAX_BATCH_ACTIONS = 50
    const val MAX_SHELL_TIMEOUT_MS = 60_000L
    const val MAX_OUTPUT_CHARS = 32_000
    const val MAX_FIND_RESULTS = 200
    const val MAX_SCREENSHOT_BYTES = 8 * 1024 * 1024
    const val AUTH_HEADER = "x-agenthub-token"
    const val TOKEN_BYTES = 32
}

/** Constant-time token comparison (no early exit on mismatch). */
fun tokenEquals(expected: String, actual: String?): Boolean {
    if (actual == null || expected.length != actual.length) return false
    var diff = 0
    for (i in expected.indices) diff = diff or (expected[i].code xor actual[i].code)
    return diff == 0
}

fun RectI.toJson(): String =
    "{\"left\":$left,\"top\":$top,\"right\":$right,\"bottom\":$bottom,\"width\":${width()},\"height\":${height()},\"cx\":${centerX()},\"cy\":${centerY()}}"

fun UiNode.toJson(): String = buildString {
    append("{\"bounds\":")
    append(bounds.toJson())
    append(",\"text\":")
    append(dev.agenthub.core.Json.str(text))
    append(",\"desc\":")
    append(dev.agenthub.core.Json.str(contentDesc))
    append(",\"id\":")
    append(dev.agenthub.core.Json.str(resourceId))
    append(",\"cls\":")
    append(dev.agenthub.core.Json.str(className))
    append(",\"pkg\":")
    append(dev.agenthub.core.Json.str(packageName))
    append(",\"clickable\":").append(clickable)
    append(",\"longClickable\":").append(longClickable)
    append(",\"scrollable\":").append(scrollable)
    append(",\"editable\":").append(editable)
    append(",\"visible\":").append(visible)
    append(",\"enabled\":").append(enabled)
    if (children.isNotEmpty()) {
        append(",\"children\":[")
        children.forEachIndexed { i, c ->
            if (i > 0) append(",")
            append(c.toJson())
        }
        append("]")
    }
    append("}")
}

fun WindowInfo.toJson(): String = buildString {
    append("{\"package\":")
    append(Json.str(packageName))
    append(",\"class\":")
    append(Json.str(className))
    append(",\"title\":")
    append(Json.str(title))
    append(",\"bounds\":")
    append(bounds.toJson())
    append(",\"nodes\":[")
    nodes.forEachIndexed { i, n ->
        if (i > 0) append(",")
        append(n.toJson())
    }
    append("]}")
}

fun ActionResult.toJson(): String = buildString {
    append("{\"ok\":").append(ok)
    append(",\"action\":")
    append(Json.str(action))
    append(",\"message\":")
    append(Json.str(message))
    append(",\"durationMs\":").append(durationMs)
    if (errorKind.isNotEmpty()) {
        append(",\"errorKind\":")
        append(Json.str(errorKind))
    }
    if (data.isNotEmpty()) {
        append(",\"data\":{")
        var first = true
        for ((k, v) in data) {
            if (!first) append(",")
            first = false
            append(Json.str(k)).append(":").append(Json.str(v))
        }
        append("}")
    }
    append("}")
}

fun matchesQuery(node: UiNode, q: FindQuery, ancestorsClickable: Boolean = false): Boolean {
    if (q.clickableOnly && !node.clickable && !ancestorsClickable) return false
    node.text.also { t ->
        q.text?.let { if (q.exact) { if (t != it) return false } else if (!t.equals(it, ignoreCase = true)) return false }
        q.textContains?.let { if (!t.contains(it, ignoreCase = true)) return false }
    }
    node.contentDesc.also { d ->
        q.contentDesc?.let { if (q.exact) { if (d != it) return false } else if (!d.equals(it, ignoreCase = true)) return false }
        q.contentDescContains?.let { if (!d.contains(it, ignoreCase = true)) return false }
    }
    q.resourceId?.let { if (node.resourceId != it) return false }
    q.resourceIdContains?.let { if (!node.resourceId.contains(it)) return false }
    q.classNameContains?.let { if (!node.className.contains(it, ignoreCase = true)) return false }
    return true
}

fun findInTree(root: UiNode, q: FindQuery): List<UiNode> {
    val max = q.maxResults.coerceIn(1, Limits.MAX_FIND_RESULTS)
    val out = ArrayList<UiNode>()
    fun walk(n: UiNode, parentClickable: Boolean) {
        if (out.size >= max) return
        if (matchesQuery(n, q, parentClickable)) out.add(n)
        val pc = parentClickable || n.clickable
        for (c in n.children) walk(c, pc)
    }
    walk(root, false)
    return out
}

fun flattenTree(root: UiNode): List<UiNode> {
    val out = ArrayList<UiNode>()
    fun walk(n: UiNode) {
        out.add(n)
        for (c in n.children) walk(c)
    }
    walk(root)
    return out
}
