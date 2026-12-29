package dev.agenthub.server

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import dev.agenthub.core.ActionResult
import dev.agenthub.core.AgentAccessibilityService
import dev.agenthub.core.DeviceFacade
import dev.agenthub.core.DeviceStatus
import dev.agenthub.core.FindQuery
import dev.agenthub.core.Json
import dev.agenthub.core.Limits
import dev.agenthub.core.RemoteAction
import dev.agenthub.core.RemoteCommand
import dev.agenthub.core.ShellFacade
import dev.agenthub.core.UiNode
import dev.agenthub.core.WindowInfo
import dev.agenthub.core.toJson
import java.io.ByteArrayOutputStream
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// HTTP route dispatcher for the on-device agent API. Pure routing +
// parsing + execution glue over DeviceFacade / ShellFacade; the socket
// layer (ServerSocket) calls handle() from its worker threads.
class ActionDispatcher(
    private val device: DeviceFacade?,
    private val shell: ShellFacade,
    private val context: Context?,
    private val startedAtMs: Long = System.currentTimeMillis(),
    private val port: Int = Limits.PORT_DEFAULT
) {

    // ── Request history + latency stats ────────────────────────────────

    private data class HistoryEntry(
        val method: String,
        val path: String,
        val ok: Boolean,
        val status: Int,
        val timestampMs: Long,
        val durationMs: Long
    )

    private val historyEntries: MutableList<HistoryEntry> =
        Collections.synchronizedList(ArrayList<HistoryEntry>())

    private val totalRequests = AtomicLong(0)
    private val errorCount = AtomicLong(0)
    private val totalDurationMs = AtomicLong(0)

    @Volatile
    private var lastDurationMs: Long = 0

    private fun recordHistory(method: String, path: String, status: Int, durationMs: Long, ts: Long) {
        val ok = status < 400
        totalRequests.incrementAndGet()
        totalDurationMs.addAndGet(durationMs)
        lastDurationMs = durationMs
        if (!ok) errorCount.incrementAndGet()
        synchronized(historyEntries) {
            historyEntries.add(HistoryEntry(method, path, ok, status, ts, durationMs))
            while (historyEntries.size > 100) historyEntries.removeAt(0)
        }
    }

    private fun historyEntryJson(e: HistoryEntry): String = buildString {
        append("{\"method\":").append(Json.str(e.method))
        append(",\"path\":").append(Json.str(e.path))
        append(",\"ok\":").append(e.ok)
        append(",\"status\":").append(e.status)
        append(",\"timestampMs\":").append(e.timestampMs)
        append(",\"durationMs\":").append(e.durationMs)
        append("}")
    }

    fun handle(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String> {
        val startNs = System.nanoTime()
        val ts = System.currentTimeMillis()
        val m = method.trim().uppercase()
        val p = normalizePath(path)
        val result = try {
            route(m, p, query, body, startNs, ts)
        } catch (t: Throwable) {
            500 to errorJson("internal error: ${t.message ?: t.javaClass.simpleName}")
        }
        val durMs = elapsedSince(startNs)
        recordHistory(m, p, result.first, durMs, ts)
        return result
    }

    private fun normalizePath(path: String): String {
        var p = path.substringBefore('?').trim()
        if (!p.startsWith("/")) p = "/$p"
        if (p.length > 1) p = p.trimEnd('/')
        return p
    }

    private fun route(
        method: String,
        path: String,
        query: Map<String, String>,
        body: String,
        startNs: Long,
        ts: Long
    ): Pair<Int, String> =
        when (path) {
            "/health" -> if (method == "GET") health(startNs) else methodNotAllowed(method, path)
            "/status" -> if (method == "GET") status() else methodNotAllowed(method, path)
            "/history" -> if (method == "GET") historyRoute(method, startNs, ts) else methodNotAllowed(method, path)
            "/screenshot" -> if (method == "GET") screenshotResponse() else methodNotAllowed(method, path)
            "/tools" -> if (method == "GET") 200 to toolsJson() else methodNotAllowed(method, path)
            "/openapi" -> if (method == "GET") 200 to openapiJson() else methodNotAllowed(method, path)
            "/dump" -> if (method == "GET") dump(query) else methodNotAllowed(method, path)
            "/find" -> if (method == "POST") find(body) else methodNotAllowed(method, path)
            "/action" -> if (method == "POST") action(body) else methodNotAllowed(method, path)
            "/batch" -> if (method == "POST") batch(body) else methodNotAllowed(method, path)
            "/shell" -> if (method == "POST") shellRoute(body) else methodNotAllowed(method, path)
            else -> 404 to errorJson("not found: $method $path")
        }

    private fun methodNotAllowed(method: String, path: String): Pair<Int, String> =
        405 to errorJson("method not allowed: $method $path")

    private fun errorJson(message: String): String =
        Json.obj("ok" to false, "error" to message)

    private fun uptimeMs(): Long = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)

    // ── GET /health ────────────────────────────────────────────────────

    private fun health(startNs: Long): Pair<Int, String> {
        // Stats include the current (in-flight) request, which is recorded
        // by handle() only after this response is built.
        val curDur = elapsedSince(startNs)
        val completed = totalRequests.get()
        val requests = completed + 1
        val avgMs = if (requests > 0) (totalDurationMs.get() + curDur) / requests else 0L
        return 200 to Json.obj(
            "ok" to true,
            "service" to "agenthub",
            "version" to "0.1.0",
            "uptimeMs" to uptimeMs(),
            "port" to port,
            "requests" to requests,
            "errors" to errorCount.get(),
            "avgMs" to avgMs,
            "lastMs" to lastDurationMs
        )
    }

    // ── GET /history ───────────────────────────────────────────────────

    private fun historyRoute(method: String, startNs: Long, ts: Long): Pair<Int, String> {
        val snapshot: List<HistoryEntry> = synchronized(historyEntries) { ArrayList(historyEntries) }
        // Include the current /history call itself (recorded by handle()
        // right after this response), latest first.
        val current = HistoryEntry(method, "/history", true, 200, ts, elapsedSince(startNs))
        val entries = listOf(current) + snapshot.reversed()
        val arr = entries.joinToString(",", "[", "]") { historyEntryJson(it) }
        return 200 to "{\"ok\":true,\"count\":${entries.size},\"history\":$arr}"
    }

    // ── GET /status ────────────────────────────────────────────────────

    private fun status(): Pair<Int, String> {
        val base: DeviceStatus? = try { device?.status() } catch (t: Throwable) { null }
        val st = base ?: DeviceStatus()
        val (zAvail, zAuth, zUid) = probeShizuku()
        val body = Json.obj(
            "ok" to true,
            "accessibilityOn" to (device != null || st.accessibilityOn),
            "shizukuAvailable" to (zAvail || st.shizukuAvailable),
            "shizukuAuthorized" to (zAuth || st.shizukuAuthorized),
            "shizukuUid" to if (zUid >= 0) zUid else st.shizukuUid,
            "screenWidth" to st.screenWidth,
            "screenHeight" to st.screenHeight,
            "density" to st.density,
            "foregroundPackage" to st.foregroundPackage,
            "foregroundClass" to st.foregroundClass,
            "batteryPercent" to st.batteryPercent,
            "isCharging" to st.isCharging,
            "sdkInt" to st.sdkInt,
            "serverPort" to if (device != null && st.serverPort > 0) st.serverPort else port,
            "uptimeMs" to uptimeMs()
        )
        return 200 to body
    }

    // (available, authorized, uid). Every Shizuku call is guarded: the
    // binder may be absent/dead and class init itself can throw.
    private fun probeShizuku(): Triple<Boolean, Boolean, Int> {
        if (context == null) return Triple(false, false, -1)
        return try {
            val available = try { rikka.shizuku.Shizuku.pingBinder() } catch (t: Throwable) { false }
            if (!available) {
                Triple(false, false, -1)
            } else {
                val authorized = try {
                    rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                } catch (t: Throwable) { false }
                val uid = if (authorized) {
                    try { rikka.shizuku.Shizuku.getUid() } catch (t: Throwable) { -1 }
                } else -1
                Triple(true, authorized, uid)
            }
        } catch (t: Throwable) {
            Triple(false, false, -1)
        }
    }

    // ── GET /tools + /openapi ──────────────────────────────────────────

    private fun toolJson(name: String, method: String, path: String, desc: String, params: List<String>): String =
        buildString {
            append("{\"name\":").append(Json.str(name))
            append(",\"method\":").append(Json.str(method))
            append(",\"path\":").append(Json.str(path))
            append(",\"description\":").append(Json.str(desc))
            append(",\"params\":").append(Json.arr(params.map { Json.str(it) }))
            append("}")
        }

    private fun toolsJson(): String {
        val tools = listOf(
            toolJson("health", "GET", "/health", "Liveness, version, uptime, port and latency stats (requests/errors/avgMs).", emptyList()),
            toolJson("status", "GET", "/status", "Merged device status: accessibility, screen, foreground app, battery, Shizuku.", emptyList()),
            toolJson("history", "GET", "/history", "Recent request history (latest first, max 100): method, path, ok, status, timestampMs, durationMs.", emptyList()),
            toolJson("screenshot", "GET", "/screenshot", "Capture screenshot as base64 PNG via accessibility takeScreenshot (API 30+); 409 when unavailable.", emptyList()),
            toolJson("tools", "GET", "/tools", "This route list (agent self-description, read this first).", emptyList()),
            toolJson("openapi", "GET", "/openapi", "Minimal OpenAPI 3.0 description of all paths.", emptyList()),
            toolJson("dump", "GET", "/dump", "Dump the current accessibility window tree as nested UiNodes.", listOf("max?")),
            toolJson("find", "POST", "/find", "Search the current window for nodes matching a FindQuery.", listOf("text?", "textContains?", "desc?", "descContains?", "id?", "idContains?", "clsContains?", "clickableOnly?", "maxResults?", "exact?")),
            toolJson("action", "POST", "/action", "Execute one action: tap, long_press, double_tap, swipe, type, set_text, key, global, launch/open_app, wait, shell, find, dump, click_text, click_desc, click_id, scroll_node, scroll_to_text, wait_until, pinch, drag, screenshot.", listOf("action", "x?", "y?", "x2?", "y2?", "rel?", "xRel?", "yRel?", "x2Rel?", "y2Rel?", "durationMs?", "text?", "desc?", "id?", "package?", "key?", "global?", "command?", "timeoutMs?", "via?", "waitMs?", "repeats?", "forward?", "steps?", "maxSwipes?", "pollMs?", "scale?", "holdMs?")),
            toolJson("batch", "POST", "/batch", "Execute a list of actions sequentially (screen state is shared, so no parallelism in-batch). Concurrency lives across separate /action and /shell requests.", listOf("actions", "stopOnError?")),
            toolJson("shell", "POST", "/shell", "Run a shell command via local or Shizuku identity.", listOf("command", "timeoutMs?", "via?"))
        )
        return "{\"ok\":true,\"tools\":[${tools.joinToString(",")}]}"
    }

    private fun openapiJson(): String {
        fun getOp(summary: String): String = buildString {
            append("{\"summary\":").append(Json.str(summary))
            append(",\"responses\":{\"200\":{\"description\":\"OK\"}}}")
        }

        fun postOp(summary: String, props: List<Pair<String, String>>): String = buildString {
            append("{\"summary\":").append(Json.str(summary))
            append(",\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\",\"properties\":{")
            append(props.joinToString(",") { "\"${it.first}\":{\"type\":${Json.str(it.second)}}" })
            append("}}}}},\"responses\":{\"200\":{\"description\":\"OK\"}}}")
        }

        val paths = listOf(
            "\"/health\":{\"get\":${getOp("Health check")}}",
            "\"/status\":{\"get\":${getOp("Merged device and Shizuku status")}}",
            "\"/history\":{\"get\":${getOp("Recent request history, latest first (max 100)")}}",
            "\"/screenshot\":{\"get\":${getOp("Capture screenshot as base64 PNG (API 30+); 409 when unavailable")}}",
            "\"/tools\":{\"get\":${getOp("List of all routes (self-description)")}}",
            "\"/openapi\":{\"get\":${getOp("OpenAPI 3.0 description of this API")}}",
            "\"/dump\":{\"get\":${getOp("Dump current accessibility window tree")}}",
            "\"/find\":{\"post\":${postOp("Find UI nodes matching a query", listOf("text" to "string", "textContains" to "string", "desc" to "string", "descContains" to "string", "id" to "string", "idContains" to "string", "clsContains" to "string", "clickableOnly" to "boolean", "maxResults" to "integer", "exact" to "boolean"))}}",
            "\"/action\":{\"post\":${postOp("Execute one UI/shell action", listOf("action" to "string", "x" to "number", "y" to "number", "x2" to "number", "y2" to "number", "rel" to "boolean", "xRel" to "boolean", "yRel" to "boolean", "x2Rel" to "boolean", "y2Rel" to "boolean", "durationMs" to "integer", "text" to "string", "desc" to "string", "id" to "string", "package" to "string", "key" to "string", "global" to "string", "command" to "string", "timeoutMs" to "integer", "via" to "string", "waitMs" to "integer", "repeats" to "integer", "forward" to "boolean", "steps" to "integer", "maxSwipes" to "integer", "pollMs" to "integer", "scale" to "number", "holdMs" to "integer"))}}",
            "\"/batch\":{\"post\":${postOp("Execute actions sequentially", listOf("actions" to "array", "stopOnError" to "boolean"))}}",
            "\"/shell\":{\"post\":${postOp("Execute a shell command", listOf("command" to "string", "timeoutMs" to "integer", "via" to "string"))}}"
        ).joinToString(",")

        return buildString {
            append("{\"openapi\":\"3.0.0\",\"info\":{")
            append("\"title\":").append(Json.str("AgentHub"))
            append(",\"version\":").append(Json.str("0.1.0"))
            append(",\"description\":").append(Json.str("On-device HTTP API: accessibility UI automation and shell execution. Agents should read /tools first."))
            append("},\"paths\":{").append(paths).append("}}")
        }
    }

    // ── GET /dump ──────────────────────────────────────────────────────

    private fun dump(query: Map<String, String>): Pair<Int, String> {
        val d = device ?: return 409 to errorJson("accessibility service not running")
        val max = (query["max"] ?: query["limit"])?.toIntOrNull()
        val window: WindowInfo = d.dumpTree().let { w ->
            if (max != null) w.copy(nodes = w.nodes.take(max.coerceAtLeast(0))) else w
        }
        return 200 to "{\"ok\":true,\"window\":${window.toJson()}}"
    }

    // ── POST /find ─────────────────────────────────────────────────────

    private fun find(body: String): Pair<Int, String> {
        val obj = parseBodyObj(body) ?: return 400 to errorJson("invalid JSON body")
        val d = device ?: return 409 to errorJson("accessibility service not running")
        val matches: List<UiNode> = d.find(parseFindQuery(obj))
        val arr = matches.joinToString(",", "[", "]") { it.toJson() }
        return 200 to "{\"ok\":true,\"count\":${matches.size},\"matches\":$arr}"
    }

    private fun parseFindQuery(obj: Map<String, Any?>): FindQuery {
        val src = Json.asObj(obj["query"]) ?: obj
        fun s(vararg keys: String): String? =
            keys.firstNotNullOfOrNull { k -> Json.asStr(src[k])?.takeIf { it.isNotBlank() } }
        fun present(vararg keys: String): Any? {
            for (k in keys) src[k]?.let { return it }
            return null
        }
        return FindQuery(
            text = s("text"),
            textContains = s("textContains"),
            contentDesc = s("desc", "contentDesc"),
            contentDescContains = s("descContains", "contentDescContains"),
            resourceId = s("id", "resourceId"),
            resourceIdContains = s("idContains", "resourceIdContains"),
            classNameContains = s("clsContains", "cls", "classNameContains"),
            clickableOnly = Json.asBool(present("clickableOnly", "clickable"), false),
            maxResults = Json.asInt(present("maxResults", "max"), 20).coerceIn(1, Limits.MAX_FIND_RESULTS),
            exact = Json.asBool(src["exact"], false)
        )
    }

    // ── POST /action + /batch ──────────────────────────────────────────

    private fun requiresDevice(action: RemoteAction): Boolean = when (action) {
        RemoteAction.SHELL, RemoteAction.WAIT, RemoteAction.STATUS -> false
        else -> true
    }

    // Actions implemented here beyond the frozen RemoteAction enum
    // (CLICK_ID, SCROLL_TO_TEXT, WAIT_UNTIL, PINCH, DRAG, SCREENSHOT):
    // parseCommand maps them onto a placeholder enum value and carries
    // the canonical name in ParsedCommand.kind.
    private val newKinds = setOf(
        "CLICK_TEXT", "CLICK_DESC", "CLICK_ID", "SCROLL_NODE", "SCROLL_TO_TEXT",
        "WAIT_UNTIL", "PINCH", "DRAG", "SCREENSHOT"
    )

    private fun action(body: String): Pair<Int, String> {
        val obj = parseBodyObj(body) ?: return 400 to errorJson("invalid JSON body")
        val parsed = parseCommand(obj)
        val cmd = parsed.cmd ?: return 400 to errorJson(parsed.error ?: "invalid action")
        if (parsed.kind == "SCREENSHOT") return screenshotResponse()
        if ((requiresDevice(cmd.action) || parsed.kind in newKinds) && device == null) {
            return 409 to errorJson("accessibility service not running")
        }
        return 200 to execute(cmd, parsed.kind, parsed.ext).toJson()
    }

    private fun batch(body: String): Pair<Int, String> {
        val obj = parseBodyObj(body) ?: return 400 to errorJson("invalid JSON body")
        val list = Json.asList(obj["actions"]) ?: return 400 to errorJson("missing actions array")
        val stopOnError = Json.asBool(obj["stopOnError"], false)
        val results = ArrayList<ActionResult>()
        for (item in list.take(Limits.MAX_BATCH_ACTIONS)) {
            val m = Json.asObj(item)
            val r: ActionResult = if (m == null) {
                ActionResult(false, "unknown", "invalid action entry")
            } else {
                val parsed = parseCommand(m)
                parsed.cmd?.let { execute(it, parsed.kind, parsed.ext) }
                    ?: ActionResult(false, parsed.rawAction.ifEmpty { "unknown" }, parsed.error ?: "unknown action")
            }
            results.add(r)
            if (stopOnError && !r.ok) break
        }
        val ok = results.all { it.ok }
        return 200 to "{\"ok\":$ok,\"results\":[${results.joinToString(",") { it.toJson() }}]}"
    }

    private data class ExtReq(
        val forward: Boolean = true,
        val steps: Int = 1,
        val maxSwipes: Int = 10,
        val timeoutMs: Long = 5_000L,
        val pollMs: Long = 250L,
        val scale: Float = 2f,
        val holdMs: Long = 500L,
        val horizontal: Boolean = false
    )

    private data class ParsedCommand(
        val cmd: RemoteCommand?,
        val error: String?,
        val rawAction: String,
        val kind: String = "",
        val ext: ExtReq = ExtReq()
    )

    private fun parseActionName(raw: String): RemoteAction? {
        val n = raw.trim().uppercase().replace('-', '_').replace(Regex("\\s+"), "_")
        return when (n) {
            "TAP", "CLICK" -> RemoteAction.TAP
            "LONG_PRESS" -> RemoteAction.LONG_PRESS
            "DOUBLE_TAP" -> RemoteAction.DOUBLE_TAP
            "SWIPE" -> RemoteAction.SWIPE
            "TYPE", "TYPE_TEXT" -> RemoteAction.TYPE_TEXT
            "SET_TEXT" -> RemoteAction.SET_TEXT
            "KEY" -> RemoteAction.KEY
            "GLOBAL", "GLOBAL_ACTION" -> RemoteAction.GLOBAL
            "LAUNCH", "OPEN_APP" -> RemoteAction.LAUNCH
            "PACKAGE" -> RemoteAction.PACKAGE
            "WAIT" -> RemoteAction.WAIT
            "SHELL" -> RemoteAction.SHELL
            // v0.2 actions present in the frozen enum.
            "CLICK_TEXT" -> RemoteAction.CLICK_TEXT
            "CLICK_DESC" -> RemoteAction.CLICK_DESC
            "SCROLL_NODE" -> RemoteAction.SCROLL_NODE
            "BATCH_OPEN", "BATCH_CLOSE" -> RemoteAction.WAIT
            "SCREENSHOT", "SCREENSHOT_PATH" -> RemoteAction.SCREENSHOT_PATH
            // v0.2 actions not (yet) in the frozen enum: placeholder
            // values, the canonical name travels in ParsedCommand.kind.
            "CLICK_ID" -> RemoteAction.FIND
            "SCROLL_TO_TEXT" -> RemoteAction.SWIPE
            "WAIT_UNTIL", "WAIT_UNTIL_TEXT", "WAIT_UNTIL_PACKAGE", "WAIT_FOR" -> RemoteAction.WAIT
            "PINCH" -> RemoteAction.SWIPE
            "DRAG" -> RemoteAction.SWIPE
            else -> try { RemoteAction.valueOf(n) } catch (e: IllegalArgumentException) { null }
        }
    }

    private fun parseCommand(obj: Map<String, Any?>): ParsedCommand {
        val raw = Json.asStr(obj["action"])?.trim().orEmpty()
        if (raw.isEmpty()) return ParsedCommand(null, "missing action", "")
        val act = parseActionName(raw) ?: return ParsedCommand(null, "unknown action: $raw", raw)
        val n = raw.trim().uppercase().replace('-', '_').replace(Regex("\\s+"), "_")
        val kind = when (n) {
            "BATCH_OPEN", "BATCH_CLOSE" -> n
            "CLICK_TEXT", "CLICK_DESC", "CLICK_ID", "SCROLL_NODE", "SCROLL_TO_TEXT",
            "PINCH", "DRAG" -> n
            "WAIT_UNTIL", "WAIT_UNTIL_TEXT", "WAIT_UNTIL_PACKAGE" -> "WAIT_UNTIL"
            "SCREENSHOT", "SCREENSHOT_PATH" -> "SCREENSHOT"
            else -> act.name
        }

        fun s(vararg keys: String): String {
            for (k in keys) Json.asStr(obj[k])?.let { return it }
            return ""
        }
        fun present(vararg keys: String): Any? {
            for (k in keys) obj[k]?.let { return it }
            return null
        }

        // Relative coordinates (0..1 fractions of screen size): convert
        // to absolute pixels here, before any tap/swipe/drag executes.
        val st: DeviceStatus? = try { device?.status() } catch (t: Throwable) { null }
        val screenW = st?.screenWidth ?: 0
        val screenH = st?.screenHeight ?: 0
        val relAll = Json.asBool(present("rel", "relative", "relativeCoords"), false)
        fun relVal(v: Float, dim: Int, vararg relKeys: String): Float {
            val explicit = present(*relKeys)
            val useRel = if (explicit != null) Json.asBool(explicit, false) else relAll
            if (!useRel || dim <= 0) return v
            return v.coerceIn(0f, 1f) * dim.toFloat()
        }
        val absX = relVal(Json.asFloat(present("x", "x1"), 0f), screenW, "xRel", "xRelative")
        val absY = relVal(Json.asFloat(present("y", "y1"), 0f), screenH, "yRel", "yRelative")
        val absX2 = relVal(Json.asFloat(present("x2", "toX"), 0f), screenW, "x2Rel", "x2Relative")
        val absY2 = relVal(Json.asFloat(present("y2", "toY"), 0f), screenH, "y2Rel", "y2Relative")

        val durationSource = present("durationMs", "duration")
        val waitSource = present("waitMs", "wait")
        val axis = s("axis").lowercase()
        val ext = ExtReq(
            forward = Json.asBool(present("forward", "scrollForward"), true),
            steps = Json.asInt(present("steps", "count"), 1).coerceIn(1, 20),
            maxSwipes = Json.asInt(present("maxSwipes", "maxScrolls"), 10).coerceIn(0, 50),
            timeoutMs = Json.asLong(present("timeoutMs", "timeout"), 5_000L).coerceIn(0L, 60_000L),
            pollMs = Json.asLong(present("pollMs", "pollIntervalMs", "intervalMs"), 250L).coerceIn(50L, 5_000L),
            scale = Json.asFloat(present("scale", "pinchScale"), 2f),
            holdMs = Json.asLong(present("holdMs", "hold", "longPressMs"), 500L).coerceIn(0L, 10_000L),
            horizontal = Json.asBool(present("horizontal"), false) || axis == "horizontal" || axis == "x"
        )
        val wantQuery = act == RemoteAction.FIND ||
            kind == "CLICK_TEXT" || kind == "CLICK_DESC" || kind == "CLICK_ID" ||
            kind == "SCROLL_TO_TEXT" || kind == "WAIT_UNTIL"
        val cmd = RemoteCommand(
            action = act,
            x = absX,
            y = absY,
            x2 = absX2,
            y2 = absY2,
            durationMs = Json.asLong(durationSource, 400L).coerceIn(0L, 60_000L),
            text = s("text"),
            query = if (wantQuery) parseFindQuery(obj) else null,
            packageName = s("package", "packageName", "pkg"),
            className = s("class", "className", "cls"),
            waitMs = Json.asLong(waitSource ?: durationSource, 0L).coerceIn(0L, 10_000L),
            globalAction = s("global", "globalAction", "key", "name"),
            shellCommand = s("command", "shellCommand", "cmd"),
            shellTimeoutMs = Json.asLong(present("timeoutMs", "shellTimeoutMs"), 15_000L).coerceIn(1L, Limits.MAX_SHELL_TIMEOUT_MS),
            shellVia = s("via", "shellVia").ifEmpty { "auto" },
            repeats = Json.asInt(present("repeats", "repeat"), 1).coerceIn(1, 20)
        )
        return ParsedCommand(cmd, null, raw, kind, ext)
    }

    private fun elapsedSince(startNs: Long): Long =
        ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

    // Executes with repeats (1..20, stop on first failure). In-batch
    // execution is sequential by design; parallelism is across requests.
    // The v0.2 kinds loop internally (steps/maxSwipes), so repeats=1.
    private fun execute(cmd: RemoteCommand, kind: String, ext: ExtReq): ActionResult {
        val startNs = System.nanoTime()
        val repeats = if (kind in newKinds) 1 else cmd.repeats.coerceIn(1, 20)
        var last: ActionResult? = null
        try {
            for (i in 0 until repeats) {
                last = executeOnce(cmd, kind, ext)
                if (!last.ok) break
            }
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            return ActionResult(false, kind.ifEmpty { cmd.action.name }, t.message ?: t.javaClass.simpleName, durationMs = elapsedSince(startNs))
        }
        val r = last ?: ActionResult(false, kind.ifEmpty { cmd.action.name }, "no result")
        return r.copy(durationMs = elapsedSince(startNs))
    }

    private fun noDevice(actionName: String): ActionResult =
        ActionResult(false, actionName, "accessibility service not running")

    // ── Extended-service capability (reflection) ───────────────────────
    // The real AgentAccessibilityService may grow clickNode/scrollNode/
    // scrollToText/pinch/drag/waitUntilText/waitUntilPackage. Those are
    // not declared in the frozen DeviceFacade contract, so call them by
    // reflection when (and only when) device is that service: absent
    // method or type mismatch -> (false, null) and the caller falls back
    // to plain DeviceFacade calls. First=true means "method was invoked"
    // (second is its return value, false/null on throw).

    private fun callExtended(
        d: DeviceFacade,
        names: List<String>,
        argSets: List<List<Any?>>
    ): Pair<Boolean, Any?> {
        if (d !is AgentAccessibilityService) return false to null
        for (name in names) {
            val methods = gatherMethods(d.javaClass, name)
            if (methods.isEmpty()) continue
            for (args in argSets) {
                for (m in methods) {
                    if (m.parameterCount != args.size) continue
                    val conv = convertArgs(m.parameterTypes, args) ?: continue
                    return try {
                        m.isAccessible = true
                        true to m.invoke(d, *conv)
                    } catch (t: Throwable) {
                        true to null
                    }
                }
            }
        }
        return false to null
    }

    private fun gatherMethods(cls: Class<*>, name: String): List<Method> {
        val out = ArrayList<Method>()
        var c: Class<*>? = cls
        while (c != null) {
            for (m in c.declaredMethods) if (m.name == name && !out.contains(m)) out.add(m)
            c = c.superclass
        }
        for (m in cls.methods) if (m.name == name && !out.contains(m)) out.add(m)
        return out
    }

    private fun convertArgs(params: Array<Class<*>>, args: List<Any?>): Array<Any?>? {
        if (params.size != args.size) return null
        val out = arrayOfNulls<Any>(params.size)
        for (i in params.indices) {
            val p = params[i]
            val a = args[i]
            if (a == null) {
                if (p.isPrimitive) return null
                out[i] = null
                continue
            }
            when {
                p == String::class.java -> out[i] = a.toString()
                p == Boolean::class.javaPrimitiveType || p == java.lang.Boolean::class.java ->
                    out[i] = a as? Boolean ?: return null
                p == Int::class.javaPrimitiveType || p == java.lang.Integer::class.java ->
                    out[i] = (a as? Number)?.toInt() ?: return null
                p == Long::class.javaPrimitiveType || p == java.lang.Long::class.java ->
                    out[i] = (a as? Number)?.toLong() ?: return null
                p == Float::class.javaPrimitiveType || p == java.lang.Float::class.java ->
                    out[i] = (a as? Number)?.toFloat() ?: return null
                p == Double::class.javaPrimitiveType || p == java.lang.Double::class.java ->
                    out[i] = (a as? Number)?.toDouble() ?: return null
                p.isInstance(a) -> out[i] = a
                else -> return null
            }
        }
        return out
    }

    private fun extBool(d: DeviceFacade, names: List<String>, argSets: List<List<Any?>>): Boolean {
        val (found, value) = callExtended(d, names, argSets)
        return found && value == true
    }

    // ── Fallback helpers for the v0.2 kinds ────────────────────────────

    private fun clickByQuery(d: DeviceFacade, kind: String, q: FindQuery, label: String): ActionResult {
        val blank = q.text.isNullOrBlank() && q.textContains.isNullOrBlank() &&
            q.contentDesc.isNullOrBlank() && q.contentDescContains.isNullOrBlank() &&
            q.resourceId.isNullOrBlank() && q.resourceIdContains.isNullOrBlank()
        if (blank) return ActionResult(false, kind, "missing $label")
        val query = q.copy(clickableOnly = false, maxResults = q.maxResults.coerceAtLeast(20))
        val matches: List<UiNode> = try {
            d.find(query)
        } catch (t: Throwable) {
            return ActionResult(false, kind, "find failed: ${t.message ?: t.javaClass.simpleName}")
        }
        val node = matches.firstOrNull { it.clickable } ?: matches.firstOrNull()
            ?: return ActionResult(false, kind, "not found: $label", mapOf("count" to "0"))
        if (node.bounds.isEmpty()) {
            return ActionResult(false, kind, "empty bounds for: $label")
        }
        val cx = node.bounds.centerX().toFloat()
        val cy = node.bounds.centerY().toFloat()
        val ok = try { d.tap(cx, cy) } catch (t: Throwable) { false }
        return ActionResult(
            ok, kind, if (ok) "" else "tap returned false",
            mapOf(
                "text" to node.text,
                "desc" to node.contentDesc,
                "id" to node.resourceId,
                "x" to cx.toString(),
                "y" to cy.toString(),
                "clickable" to node.clickable.toString(),
                "count" to matches.size.toString()
            )
        )
    }

    private fun screenSize(d: DeviceFacade): Pair<Int, Int> {
        val st: DeviceStatus? = try { d.status() } catch (t: Throwable) { null }
        return (st?.screenWidth ?: 0) to (st?.screenHeight ?: 0)
    }

    private fun centerSwipeOnce(d: DeviceFacade, forward: Boolean, horizontal: Boolean): Boolean {
        val (w, h) = screenSize(d)
        if (w <= 0 || h <= 0) return false
        val cx = w / 2f
        val cy = h / 2f
        val dx = w * 0.3f
        val dy = h * 0.3f
        return try {
            if (horizontal) {
                if (forward) d.swipe(cx + dx, cy, cx - dx, cy, 400L)
                else d.swipe(cx - dx, cy, cx + dx, cy, 400L)
            } else {
                if (forward) d.swipe(cx, cy + dy, cx, cy - dy, 400L)
                else d.swipe(cx, cy - dy, cx, cy + dy, 400L)
            }
        } catch (t: Throwable) {
            false
        }
    }

    private fun executeOnce(cmd: RemoteCommand, kind: String, ext: ExtReq): ActionResult {
        val name = kind.ifEmpty { cmd.action.name }
        val d = device

        fun res(ok: Boolean, message: String = "", data: Map<String, String> = emptyMap()): ActionResult =
            ActionResult(ok, name, message, data)

        fun boolRes(ok: Boolean, label: String): ActionResult =
            res(ok, if (ok) "" else "$label returned false")

        return when (name) {
            "TAP" -> if (d == null) noDevice(name) else boolRes(d.tap(cmd.x, cmd.y), "tap")
            "LONG_PRESS" ->
                if (d == null) noDevice(name) else boolRes(d.longPress(cmd.x, cmd.y, cmd.durationMs), "long_press")
            "DOUBLE_TAP" ->
                if (d == null) noDevice(name) else boolRes(d.doubleTap(cmd.x, cmd.y), "double_tap")
            "SWIPE" ->
                if (d == null) noDevice(name) else boolRes(d.swipe(cmd.x, cmd.y, cmd.x2, cmd.y2, cmd.durationMs), "swipe")
            "TYPE_TEXT" ->
                if (d == null) noDevice(name) else boolRes(d.typeText(cmd.text), "type")
            "SET_TEXT" ->
                if (d == null) noDevice(name) else boolRes(d.setTextOnFocused(cmd.text), "set_text")
            "KEY" ->
                if (d == null) noDevice(name) else boolRes(d.key(cmd.globalAction.ifEmpty { cmd.text }), "key")
            "GLOBAL" ->
                if (d == null) noDevice(name) else boolRes(d.globalAction(cmd.globalAction.ifEmpty { cmd.text }), "global")
            "LAUNCH", "PACKAGE" ->
                if (d == null) noDevice(name) else boolRes(d.launch(cmd.packageName), "launch")
            "BATCH_OPEN", "BATCH_CLOSE" ->
                res(true, "use /batch (POST /batch runs actions sequentially)")
            "WAIT" -> {
                Thread.sleep(cmd.waitMs.coerceIn(0L, 10_000L))
                res(true)
            }
            "SHELL" -> {
                if (cmd.shellCommand.isBlank()) {
                    res(false, "empty shell command")
                } else {
                    val r = shell.exec(
                        cmd.shellCommand,
                        cmd.shellTimeoutMs.coerceIn(1L, Limits.MAX_SHELL_TIMEOUT_MS),
                        cmd.shellVia
                    )
                    res(
                        r.ok,
                        if (r.ok) "" else "exitCode=${r.exitCode}",
                        mapOf(
                            "stdout" to r.stdout.take(Limits.MAX_OUTPUT_CHARS),
                            "stderr" to r.stderr.take(Limits.MAX_OUTPUT_CHARS),
                            "exitCode" to r.exitCode.toString(),
                            "timedOut" to r.timedOut.toString(),
                            "via" to r.via
                        )
                    )
                }
            }
            "FIND" ->
                if (d == null) noDevice(name) else {
                    val matches = d.find(cmd.query ?: FindQuery())
                    res(true, "", mapOf("count" to matches.size.toString()))
                }
            "DUMP" ->
                if (d == null) noDevice(name) else {
                    val w = d.dumpTree()
                    res(true, "", mapOf("package" to w.packageName, "class" to w.className, "nodes" to w.nodes.size.toString()))
                }
            "STATUS" -> {
                val st = try { d?.status() } catch (t: Throwable) { null }
                res(true, "", mapOf(
                    "accessibilityOn" to (d != null).toString(),
                    "foregroundPackage" to (st?.foregroundPackage ?: ""),
                    "foregroundClass" to (st?.foregroundClass ?: "")
                ))
            }
            "CLICK_TEXT" ->
                if (d == null) noDevice(name) else {
                    val q = cmd.query ?: FindQuery(text = cmd.text)
                    if (extBool(d, listOf("clickNode", "clickText", "clickByQuery"),
                            listOf(listOf<Any?>(q), listOf<Any?>(cmd.text)))) {
                        res(true, "", mapOf("via" to "extended"))
                    } else {
                        clickByQuery(d, name, q, "text=${q.text ?: q.textContains ?: cmd.text}")
                    }
                }
            "CLICK_DESC" ->
                if (d == null) noDevice(name) else {
                    val q = cmd.query ?: FindQuery(contentDesc = cmd.text)
                    if (extBool(d, listOf("clickNode", "clickDesc", "clickByQuery"),
                            listOf(listOf<Any?>(q), listOf<Any?>(cmd.text)))) {
                        res(true, "", mapOf("via" to "extended"))
                    } else {
                        clickByQuery(d, name, q, "desc=${q.contentDesc ?: q.contentDescContains ?: cmd.text}")
                    }
                }
            "CLICK_ID" ->
                if (d == null) noDevice(name) else {
                    val q = cmd.query ?: FindQuery(resourceId = cmd.text)
                    if (extBool(d, listOf("clickNode", "clickId", "clickByQuery"),
                            listOf(listOf<Any?>(q), listOf<Any?>(cmd.text)))) {
                        res(true, "", mapOf("via" to "extended"))
                    } else {
                        clickByQuery(d, name, q, "id=${q.resourceId ?: q.resourceIdContains ?: cmd.text}")
                    }
                }
            "SCROLL_NODE" ->
                if (d == null) noDevice(name) else {
                    if (extBool(d, listOf("scrollNode", "scroll"),
                            listOf(
                                listOf<Any?>(ext.forward, ext.steps),
                                listOf<Any?>(ext.forward),
                                listOf<Any?>(ext.steps)
                            ))) {
                        res(true, "", mapOf("via" to "extended", "steps" to ext.steps.toString()))
                    } else {
                        val (w, h) = screenSize(d)
                        if (w <= 0 || h <= 0) {
                            res(false, "screen size unknown")
                        } else {
                            var done = 0
                            var failed = false
                            for (i in 0 until ext.steps) {
                                if (!centerSwipeOnce(d, ext.forward, ext.horizontal)) { failed = true; break }
                                done++
                            }
                            res(!failed, if (failed) "swipe returned false" else "",
                                mapOf("steps" to done.toString(), "forward" to ext.forward.toString()))
                        }
                    }
                }
            "SCROLL_TO_TEXT" ->
                if (d == null) noDevice(name) else {
                    val target = cmd.query?.text ?: cmd.query?.textContains ?: cmd.text
                    if (target.isNullOrBlank()) {
                        res(false, "missing text")
                    } else if (extBool(d, listOf("scrollToText"),
                            listOf(
                                listOf<Any?>(target, ext.maxSwipes),
                                listOf<Any?>(target)
                            ))) {
                        res(true, "", mapOf("via" to "extended", "text" to target))
                    } else {
                        val q = FindQuery(textContains = target, maxResults = 20)
                        var swipes = 0
                        var found = false
                        var failed = false
                        while (true) {
                            val matches = try { d.find(q) } catch (t: Throwable) { emptyList() }
                            if (matches.isNotEmpty()) { found = true; break }
                            if (swipes >= ext.maxSwipes) break
                            if (!centerSwipeOnce(d, true, false)) { failed = true; break }
                            swipes++
                        }
                        when {
                            found -> res(true, "", mapOf("text" to target, "swipes" to swipes.toString()))
                            failed -> res(false, "swipe returned false",
                                mapOf("text" to target, "swipes" to swipes.toString()))
                            else -> res(false, "text not found after $swipes swipes: $target",
                                mapOf("text" to target, "swipes" to swipes.toString()))
                        }
                    }
                }
            "WAIT_UNTIL" ->
                if (d == null) noDevice(name) else {
                    val textP = cmd.query?.text ?: cmd.query?.textContains ?: cmd.text
                    val pkgP = cmd.packageName
                    val hasText = !textP.isNullOrBlank()
                    val hasPkg = pkgP.isNotBlank()
                    when {
                        !hasText && !hasPkg -> res(false, "missing text/package condition")
                        hasText && !hasPkg && extBool(d, listOf("waitUntilText"),
                                listOf(
                                    listOf<Any?>(textP, ext.timeoutMs, ext.pollMs),
                                    listOf<Any?>(textP, ext.timeoutMs)
                                )) -> res(true, "", mapOf("via" to "extended", "text" to textP.orEmpty()))
                        hasPkg && !hasText && extBool(d, listOf("waitUntilPackage"),
                                listOf(
                                    listOf<Any?>(pkgP, ext.timeoutMs, ext.pollMs),
                                    listOf<Any?>(pkgP, ext.timeoutMs)
                                )) -> res(true, "", mapOf("via" to "extended", "package" to pkgP))
                        else -> {
                            val deadline = System.nanoTime() + ext.timeoutMs.coerceAtLeast(0L) * 1_000_000L
                            var ok = false
                            var polls = 0
                            while (true) {
                                polls++
                                var cond = true
                                if (hasText) {
                                    val m = try {
                                        d.find(FindQuery(textContains = textP, maxResults = 20))
                                    } catch (t: Throwable) { emptyList() }
                                    if (m.isEmpty()) cond = false
                                }
                                if (cond && hasPkg) {
                                    val st: DeviceStatus? = try { d.status() } catch (t: Throwable) { null }
                                    if (!st?.foregroundPackage.equals(pkgP, ignoreCase = true)) cond = false
                                }
                                if (cond) { ok = true; break }
                                if (System.nanoTime() >= deadline) break
                                Thread.sleep(ext.pollMs.coerceIn(50L, 5_000L))
                            }
                            if (ok) {
                                res(true, "", mapOf(
                                    "text" to textP.orEmpty(), "package" to pkgP, "polls" to polls.toString()
                                ))
                            } else {
                                res(false, "timeout waiting for text=${textP.orEmpty()} package=$pkgP",
                                    mapOf(
                                        "text" to textP.orEmpty(), "package" to pkgP, "polls" to polls.toString()
                                    ))
                            }
                        }
                    }
                }
            "PINCH" ->
                if (d == null) noDevice(name) else {
                    if (extBool(d, listOf("pinch"),
                            listOf(
                                listOf<Any?>(cmd.x, cmd.y, ext.scale, cmd.durationMs),
                                listOf<Any?>(cmd.x, cmd.y, ext.scale),
                                listOf<Any?>(cmd.x, cmd.y, ext.scale, cmd.durationMs.toInt())
                            ))) {
                        res(true, "", mapOf("via" to "extended"))
                    } else {
                        res(false, "pinch requires updated service")
                    }
                }
            "DRAG" ->
                if (d == null) noDevice(name) else {
                    if (extBool(d, listOf("drag", "dragPath"),
                            listOf(
                                listOf<Any?>(cmd.x, cmd.y, cmd.x2, cmd.y2, cmd.durationMs),
                                listOf<Any?>(cmd.x, cmd.y, cmd.x2, cmd.y2),
                                listOf<Any?>(cmd.x, cmd.y, cmd.x2, cmd.y2, ext.holdMs, cmd.durationMs)
                            ))) {
                        res(true, "", mapOf("via" to "extended"))
                    } else {
                        // Approximation only: hold, then swipe. Still reports
                        // failure honestly, per contract.
                        try { d.longPress(cmd.x, cmd.y, ext.holdMs) } catch (t: Throwable) { }
                        try { d.swipe(cmd.x, cmd.y, cmd.x2, cmd.y2, cmd.durationMs) } catch (t: Throwable) { }
                        res(false, "drag requires updated service (approximated with long-press + swipe)")
                    }
                }
            "SCREENSHOT" -> {
                // Direct /action calls are intercepted in action() for the
                // 409/top-level shape; this path serves /batch entries.
                val shot = captureScreenshot()
                val bytes = shot.bytes
                if (bytes == null) {
                    res(false, shot.error ?: "screenshot unavailable")
                } else {
                    res(true, "", mapOf(
                        "encoding" to "base64",
                        "mime" to "image/png",
                        "bytes" to bytes.size.toString(),
                        "data" to encodeBase64(bytes)
                    ))
                }
            }
            else -> res(false, "unsupported action: $name")
        }
    }

    // ── Screenshot (GET /screenshot + SCREENSHOT action) ───────────────
    // AccessibilityService.takeScreenshot is API 30+. Below that (or with
    // no running service) this honestly reports 409 instead of faking a
    // capture. Everything is guarded: any failure -> 409, never 500-hang.

    private data class ShotResult(val bytes: ByteArray?, val error: String?)

    private fun encodeBase64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    private fun captureScreenshot(): ShotResult {
        val unavailable = "screenshot via accessibility requires API30+ / not available"
        return try {
            if (Build.VERSION.SDK_INT < 30) return ShotResult(null, unavailable)
            val svc = (device as? AgentAccessibilityService) ?: AgentAccessibilityService.instance
                ?: return ShotResult(null, unavailable)
            val latch = CountDownLatch(1)
            val bytesRef = AtomicReference<ByteArray?>()
            val errRef = AtomicReference<String?>()
            val executor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "agenthub-screenshot").apply { isDaemon = true }
            }
            try {
                svc.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    executor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            try {
                                val hb = result.hardwareBuffer
                                val bmp: Bitmap? = try {
                                    Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                                } finally {
                                    try { hb.close() } catch (t: Throwable) { }
                                }
                                if (bmp == null) {
                                    errRef.set("screenshot conversion failed")
                                } else {
                                    val baos = ByteArrayOutputStream()
                                    val compressed = bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                                    try { bmp.recycle() } catch (t: Throwable) { }
                                    if (compressed) bytesRef.set(baos.toByteArray())
                                    else errRef.set("screenshot compression failed")
                                }
                            } catch (t: Throwable) {
                                errRef.set("screenshot conversion failed: ${t.message ?: t.javaClass.simpleName}")
                            } finally {
                                latch.countDown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            errRef.set("$unavailable (takeScreenshot failed: $errorCode)")
                            latch.countDown()
                        }
                    }
                )
                val done = latch.await(5, TimeUnit.SECONDS)
                if (!done) {
                    ShotResult(null, "$unavailable (timeout)")
                } else {
                    val bytes = bytesRef.get()
                    when {
                        bytes == null -> ShotResult(null, errRef.get() ?: unavailable)
                        bytes.size > Limits.MAX_SCREENSHOT_BYTES ->
                            ShotResult(null, "screenshot too large: ${bytes.size} bytes exceeds limit ${Limits.MAX_SCREENSHOT_BYTES}")
                        else -> ShotResult(bytes, null)
                    }
                }
            } finally {
                executor.shutdownNow()
            }
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            ShotResult(null, unavailable)
        }
    }

    private fun screenshotResponse(): Pair<Int, String> {
        val shot = captureScreenshot()
        val bytes = shot.bytes
        if (bytes == null) {
            val msg = shot.error ?: "screenshot via accessibility requires API30+ / not available"
            return 409 to Json.obj("ok" to false, "error" to msg, "action" to "SCREENSHOT")
        }
        val b64 = encodeBase64(bytes)
        val body = buildString {
            append("{\"ok\":true,\"action\":\"SCREENSHOT\"")
            append(",\"encoding\":").append(Json.str("base64"))
            append(",\"mime\":").append(Json.str("image/png"))
            append(",\"bytes\":").append(bytes.size)
            append(",\"data\":").append(Json.str(b64))
            append("}")
        }
        return 200 to body
    }

    // ── POST /shell ────────────────────────────────────────────────────

    private fun shellRoute(body: String): Pair<Int, String> {
        val obj = parseBodyObj(body) ?: return 400 to errorJson("invalid JSON body")
        val command = (Json.asStr(obj["command"]) ?: Json.asStr(obj["cmd"]) ?: "")
        if (command.isBlank()) return 400 to errorJson("empty command")
        val timeoutMs = Json.asLong(obj["timeoutMs"], 15_000L).coerceIn(1L, Limits.MAX_SHELL_TIMEOUT_MS)
        val via = Json.asStr(obj["via"]) ?: "auto"
        val startNs = System.nanoTime()
        val r = try {
            shell.exec(command, timeoutMs, via)
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            return 500 to errorJson("shell error: ${t.message ?: t.javaClass.simpleName}")
        }
        return 200 to Json.obj(
            "ok" to r.ok,
            "stdout" to r.stdout.take(Limits.MAX_OUTPUT_CHARS),
            "stderr" to r.stderr.take(Limits.MAX_OUTPUT_CHARS),
            "exitCode" to r.exitCode,
            "timedOut" to r.timedOut,
            "via" to r.via,
            "durationMs" to elapsedSince(startNs)
        )
    }

    // ── Body parsing ───────────────────────────────────────────────────

    private fun parseBodyObj(body: String): Map<String, Any?>? {
        if (body.isBlank()) return emptyMap()
        val v = try { Json.parse(body) } catch (t: Throwable) { return null }
        return Json.asObj(v)
    }
}
