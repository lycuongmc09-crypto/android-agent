package dev.agenthub.server

import android.content.Context
import android.content.pm.PackageManager
import dev.agenthub.core.ActionResult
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

    fun handle(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String> {
        return try {
            route(method.trim().uppercase(), normalizePath(path), query, body)
        } catch (t: Throwable) {
            500 to errorJson("internal error: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun normalizePath(path: String): String {
        var p = path.substringBefore('?').trim()
        if (!p.startsWith("/")) p = "/$p"
        if (p.length > 1) p = p.trimEnd('/')
        return p
    }

    private fun route(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String> =
        when (path) {
            "/health" -> if (method == "GET") health() else methodNotAllowed(method, path)
            "/status" -> if (method == "GET") status() else methodNotAllowed(method, path)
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

    private fun health(): Pair<Int, String> = 200 to Json.obj(
        "ok" to true,
        "service" to "agenthub",
        "version" to "0.1.0",
        "uptimeMs" to uptimeMs(),
        "port" to port
    )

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
            toolJson("health", "GET", "/health", "Liveness, version, uptime and port.", emptyList()),
            toolJson("status", "GET", "/status", "Merged device status: accessibility, screen, foreground app, battery, Shizuku.", emptyList()),
            toolJson("tools", "GET", "/tools", "This route list (agent self-description, read this first).", emptyList()),
            toolJson("openapi", "GET", "/openapi", "Minimal OpenAPI 3.0 description of all paths.", emptyList()),
            toolJson("dump", "GET", "/dump", "Dump the current accessibility window tree as nested UiNodes.", listOf("max?")),
            toolJson("find", "POST", "/find", "Search the current window for nodes matching a FindQuery.", listOf("text?", "textContains?", "desc?", "descContains?", "id?", "idContains?", "clsContains?", "clickableOnly?", "maxResults?", "exact?")),
            toolJson("action", "POST", "/action", "Execute one action: tap, long_press, double_tap, swipe, type, set_text, key, global, launch/open_app, wait, shell, find, dump.", listOf("action", "x?", "y?", "x2?", "y2?", "durationMs?", "text?", "package?", "key?", "global?", "command?", "timeoutMs?", "via?", "waitMs?", "repeats?")),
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
            "\"/tools\":{\"get\":${getOp("List of all routes (self-description)")}}",
            "\"/openapi\":{\"get\":${getOp("OpenAPI 3.0 description of this API")}}",
            "\"/dump\":{\"get\":${getOp("Dump current accessibility window tree")}}",
            "\"/find\":{\"post\":${postOp("Find UI nodes matching a query", listOf("text" to "string", "textContains" to "string", "desc" to "string", "descContains" to "string", "id" to "string", "idContains" to "string", "clsContains" to "string", "clickableOnly" to "boolean", "maxResults" to "integer", "exact" to "boolean"))}}",
            "\"/action\":{\"post\":${postOp("Execute one UI/shell action", listOf("action" to "string", "x" to "number", "y" to "number", "x2" to "number", "y2" to "number", "durationMs" to "integer", "text" to "string", "package" to "string", "key" to "string", "global" to "string", "command" to "string", "timeoutMs" to "integer", "via" to "string", "waitMs" to "integer", "repeats" to "integer"))}}",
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

    private fun action(body: String): Pair<Int, String> {
        val obj = parseBodyObj(body) ?: return 400 to errorJson("invalid JSON body")
        val parsed = parseCommand(obj)
        val cmd = parsed.cmd ?: return 400 to errorJson(parsed.error ?: "invalid action")
        if (requiresDevice(cmd.action) && device == null) {
            return 409 to errorJson("accessibility service not running")
        }
        return 200 to execute(cmd).toJson()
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
                parsed.cmd?.let { execute(it) }
                    ?: ActionResult(false, parsed.rawAction.ifEmpty { "unknown" }, parsed.error ?: "unknown action")
            }
            results.add(r)
            if (stopOnError && !r.ok) break
        }
        val ok = results.all { it.ok }
        return 200 to "{\"ok\":$ok,\"results\":[${results.joinToString(",") { it.toJson() }}]}"
    }

    private data class ParsedCommand(val cmd: RemoteCommand?, val error: String?, val rawAction: String)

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
            else -> try { RemoteAction.valueOf(n) } catch (e: IllegalArgumentException) { null }
        }
    }

    private fun parseCommand(obj: Map<String, Any?>): ParsedCommand {
        val raw = Json.asStr(obj["action"])?.trim().orEmpty()
        if (raw.isEmpty()) return ParsedCommand(null, "missing action", "")
        val act = parseActionName(raw) ?: return ParsedCommand(null, "unknown action: $raw", raw)

        fun s(vararg keys: String): String {
            for (k in keys) Json.asStr(obj[k])?.let { return it }
            return ""
        }
        fun present(vararg keys: String): Any? {
            for (k in keys) obj[k]?.let { return it }
            return null
        }

        val durationSource = present("durationMs", "duration")
        val waitSource = present("waitMs", "wait")
        val cmd = RemoteCommand(
            action = act,
            x = Json.asFloat(present("x", "x1"), 0f),
            y = Json.asFloat(present("y", "y1"), 0f),
            x2 = Json.asFloat(present("x2", "toX"), 0f),
            y2 = Json.asFloat(present("y2", "toY"), 0f),
            durationMs = Json.asLong(durationSource, 400L).coerceIn(0L, 60_000L),
            text = s("text"),
            query = if (act == RemoteAction.FIND) parseFindQuery(obj) else null,
            packageName = s("package", "packageName", "pkg"),
            className = s("class", "className", "cls"),
            waitMs = Json.asLong(waitSource ?: durationSource, 0L).coerceIn(0L, 10_000L),
            globalAction = s("global", "globalAction", "key", "name"),
            shellCommand = s("command", "shellCommand", "cmd"),
            shellTimeoutMs = Json.asLong(present("timeoutMs", "shellTimeoutMs"), 15_000L).coerceIn(1L, Limits.MAX_SHELL_TIMEOUT_MS),
            shellVia = s("via", "shellVia").ifEmpty { "auto" },
            repeats = Json.asInt(present("repeats", "repeat"), 1).coerceIn(1, 20)
        )
        return ParsedCommand(cmd, null, raw)
    }

    private fun elapsedSince(startNs: Long): Long =
        ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

    // Executes with repeats (1..20, stop on first failure). In-batch
    // execution is sequential by design; parallelism is across requests.
    private fun execute(cmd: RemoteCommand): ActionResult {
        val startNs = System.nanoTime()
        val repeats = cmd.repeats.coerceIn(1, 20)
        var last: ActionResult? = null
        try {
            for (i in 0 until repeats) {
                last = executeOnce(cmd)
                if (!last.ok) break
            }
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            return ActionResult(false, cmd.action.name, t.message ?: t.javaClass.simpleName, durationMs = elapsedSince(startNs))
        }
        val r = last ?: ActionResult(false, cmd.action.name, "no result")
        return r.copy(durationMs = elapsedSince(startNs))
    }

    private fun noDevice(actionName: String): ActionResult =
        ActionResult(false, actionName, "accessibility service not running")

    private fun executeOnce(cmd: RemoteCommand): ActionResult {
        val name = cmd.action.name
        val d = device

        fun res(ok: Boolean, message: String = "", data: Map<String, String> = emptyMap()): ActionResult =
            ActionResult(ok, name, message, data)

        fun boolRes(ok: Boolean, label: String): ActionResult =
            res(ok, if (ok) "" else "$label returned false")

        return when (cmd.action) {
            RemoteAction.TAP -> if (d == null) noDevice(name) else boolRes(d.tap(cmd.x, cmd.y), "tap")
            RemoteAction.LONG_PRESS ->
                if (d == null) noDevice(name) else boolRes(d.longPress(cmd.x, cmd.y, cmd.durationMs), "long_press")
            RemoteAction.DOUBLE_TAP ->
                if (d == null) noDevice(name) else boolRes(d.doubleTap(cmd.x, cmd.y), "double_tap")
            RemoteAction.SWIPE ->
                if (d == null) noDevice(name) else boolRes(d.swipe(cmd.x, cmd.y, cmd.x2, cmd.y2, cmd.durationMs), "swipe")
            RemoteAction.TYPE_TEXT ->
                if (d == null) noDevice(name) else boolRes(d.typeText(cmd.text), "type")
            RemoteAction.SET_TEXT ->
                if (d == null) noDevice(name) else boolRes(d.setTextOnFocused(cmd.text), "set_text")
            RemoteAction.KEY ->
                if (d == null) noDevice(name) else boolRes(d.key(cmd.globalAction.ifEmpty { cmd.text }), "key")
            RemoteAction.GLOBAL ->
                if (d == null) noDevice(name) else boolRes(d.globalAction(cmd.globalAction.ifEmpty { cmd.text }), "global")
            RemoteAction.LAUNCH, RemoteAction.PACKAGE ->
                if (d == null) noDevice(name) else boolRes(d.launch(cmd.packageName), "launch")
            RemoteAction.WAIT -> {
                Thread.sleep(cmd.waitMs.coerceIn(0L, 10_000L))
                res(true)
            }
            RemoteAction.SHELL -> {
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
            RemoteAction.FIND ->
                if (d == null) noDevice(name) else {
                    val matches = d.find(cmd.query ?: FindQuery())
                    res(true, "", mapOf("count" to matches.size.toString()))
                }
            RemoteAction.DUMP ->
                if (d == null) noDevice(name) else {
                    val w = d.dumpTree()
                    res(true, "", mapOf("package" to w.packageName, "class" to w.className, "nodes" to w.nodes.size.toString()))
                }
            RemoteAction.STATUS -> {
                val st = try { d?.status() } catch (t: Throwable) { null }
                res(true, "", mapOf(
                    "accessibilityOn" to (d != null).toString(),
                    "foregroundPackage" to (st?.foregroundPackage ?: ""),
                    "foregroundClass" to (st?.foregroundClass ?: "")
                ))
            }
            else -> res(false, "unsupported action: $name")
        }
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
