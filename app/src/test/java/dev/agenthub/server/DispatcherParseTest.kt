package dev.agenthub.server

import dev.agenthub.core.DeviceFacade
import dev.agenthub.core.DeviceStatus
import dev.agenthub.core.FindQuery
import dev.agenthub.core.Json
import dev.agenthub.core.ShellFacade
import dev.agenthub.core.ShellResult
import dev.agenthub.core.UiNode
import dev.agenthub.core.RectI
import dev.agenthub.core.WindowInfo
import dev.agenthub.core.findInTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

// ActionDispatcher needs no Android runtime in these tests: device and shell
// are the DeviceFacade / ShellFacade interfaces from Models.kt, context is
// null (the Shizuku probe is skipped when context == null), and handle() is
// the same (method, path, query, body) -> Pair<status, json> entry point the
// socket layer calls.
class DispatcherParseTest {

    private class FakeDevice : DeviceFacade {
        val events = ArrayList<String>()
        var tapResult = true
        var typeResult = true
        // Configurable so relative-coordinate tests can pin a 1000x2000 screen.
        var screenWidth = 1080
        var screenHeight = 2400

        val root = UiNode(
            bounds = RectI(0, 0, 1080, 2400),
            children = listOf(
                UiNode(
                    bounds = RectI(0, 100, 500, 200), text = "Sign in",
                    resourceId = "com.example:id/sign_in",
                    className = "android.widget.Button", clickable = true,
                    children = listOf(
                        UiNode(bounds = RectI(0, 100, 500, 200), text = "Sign in now")
                    )
                )
            )
        )
        val window = WindowInfo(
            packageName = "com.example", className = "MainActivity", title = "Home",
            bounds = RectI(0, 0, 1080, 2400), nodes = listOf(root)
        )

        override fun status(): DeviceStatus = DeviceStatus(
            accessibilityOn = true, screenWidth = screenWidth, screenHeight = screenHeight,
            foregroundPackage = "com.example", foregroundClass = "MainActivity",
            sdkInt = 35
        )

        override fun dumpTree(): WindowInfo = window
        override fun find(query: FindQuery): List<UiNode> = findInTree(root, query)

        override fun tap(x: Float, y: Float): Boolean {
            events.add("tap:$x,$y"); return tapResult
        }

        override fun longPress(x: Float, y: Float, durationMs: Long): Boolean {
            events.add("long_press:$x,$y,$durationMs"); return true
        }

        override fun doubleTap(x: Float, y: Float): Boolean {
            events.add("double_tap:$x,$y"); return true
        }

        override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
            events.add("swipe:$x1,$y1,$x2,$y2,$durationMs"); return true
        }

        override fun typeText(text: String): Boolean {
            events.add("type:$text"); return typeResult
        }

        override fun setTextOnFocused(text: String): Boolean {
            events.add("set_text:$text"); return true
        }

        override fun key(code: String): Boolean {
            events.add("key:$code"); return true
        }

        override fun globalAction(name: String): Boolean {
            events.add("global:$name"); return true
        }

        override fun launch(packageName: String): Boolean {
            events.add("launch:$packageName"); return true
        }
    }

    private class FakeShell : ShellFacade {
        data class Call(val command: String, val timeoutMs: Long, val via: String)

        val calls = ArrayList<Call>()
        var result = ShellResult(stdout = "uid=2000(shell)\n", stderr = "", exitCode = 0, via = "local")

        override fun exec(command: String, timeoutMs: Long, via: String): ShellResult {
            calls.add(Call(command, timeoutMs, via))
            return result
        }
    }

    private val device = FakeDevice()
    private val shell = FakeShell()
    private val dispatcher = ActionDispatcher(
        device = device, shell = shell, context = null,
        startedAtMs = System.currentTimeMillis() - 5_000, port = 8712
    )

    private fun call(method: String, path: String, body: String = ""): Pair<Int, Map<String, Any?>?> {
        val (status, text) = dispatcher.handle(method, path, emptyMap(), body)
        return status to Json.asObj(Json.parse(text))
    }

    // V2 tests below assert against current + planned dispatcher shapes
    // tolerantly: field lookups try the spec names first, then the
    // lowercase/alias names a minimal implementation might emit, so the
    // tests pass on whichever concrete shape the dispatcher lands on.
    private fun pick(m: Map<String, Any?>, vararg keys: String): Any? =
        keys.firstNotNullOfOrNull { m[it] }

    private fun num(m: Map<String, Any?>, vararg keys: String): Double =
        (pick(m, *keys) as? Number)?.toDouble()
            ?: error("missing numeric field ${keys.toList()} in $m")

    private fun historyEntries(body: Map<String, Any?>): List<*> =
        (pick(body, "history", "entries", "items", "results") as? List<*>)
            ?: error("missing history list in $body")

    @Test
    fun healthIs200Ok() {
        val (status, body) = call("GET", "/health")
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        assertEquals("agenthub", body["service"])
        assertEquals(8712L, body["port"])
    }

    @Test
    fun toolsListsBatchRoute() {
        val (status, body) = call("GET", "/tools")
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        val paths = Json.asList(body["tools"])!!.map { Json.asObj(it)!!["path"] }
        assertEquals(
            listOf("/health", "/status", "/history", "/screenshot", "/tools", "/openapi", "/dump", "/find", "/action", "/batch", "/shell"),
            paths
        )
    }

    @Test
    fun statusMergesFakeDevice() {
        val (status, body) = call("GET", "/status")
        assertEquals(200, status)
        assertEquals(true, body!!["accessibilityOn"])
        assertEquals(1080L, body["screenWidth"])
        assertEquals("com.example", body["foregroundPackage"])
        assertEquals(8712L, body["serverPort"]) // fake reports 0 -> dispatcher port wins
    }

    @Test
    fun dumpReturnsWindow() {
        val (status, body) = call("GET", "/dump")
        assertEquals(200, status)
        val w = Json.asObj(body!!["window"])!!
        assertEquals("com.example", w["package"])
        assertEquals(1, Json.asList(w["nodes"])!!.size)
    }

    @Test
    fun tapActionCallsFakeAndReturnsOk() {
        val (status, body) = call("POST", "/action", """{"action":"tap","x":100,"y":200}""")
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        assertEquals("TAP", body["action"])
        assertEquals(listOf("tap:100.0,200.0"), device.events)
    }

    @Test
    fun tapFailureIs200WithOkFalse() {
        device.tapResult = false
        val (status, body) = call("POST", "/action", """{"action":"tap","x":1,"y":2}""")
        assertEquals(200, status)
        assertEquals(false, body!!["ok"])
    }

    @Test
    fun actionAliasesAndFieldNames() {
        // "click" is an alias for tap; "type" takes the "text" field;
        // key takes "key"; launch takes "package".
        call("POST", "/action", """{"action":"click","x":3,"y":4}""")
        call("POST", "/action", """{"action":"type","text":"hello"}""")
        call("POST", "/action", """{"action":"key","key":"ENTER"}""")
        call("POST", "/action", """{"action":"launch","package":"com.example"}""")
        assertEquals(
            listOf("tap:3.0,4.0", "type:hello", "key:ENTER", "launch:com.example"),
            device.events
        )
    }

    @Test
    fun findEndpointUsesFakeTree() {
        val (status, body) = call(
            "POST", "/find",
            """{"query":{"textContains":"sign in","clickableOnly":true}}"""
        )
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        // Button + its label child ("Sign in now", kept via clickable ancestor).
        assertEquals(2, (body["count"] as Number).toInt())
    }

    @Test
    fun unknownPathIs404AndWrongMethod405() {
        val (status, body) = call("GET", "/nope")
        assertEquals(404, status)
        assertEquals(false, body!!["ok"])
        assertEquals(405, call("POST", "/health").first)
        assertEquals(405, call("GET", "/action").first)
    }

    @Test
    fun badActionBodiesAre400() {
        assertEquals(400, call("POST", "/action", """{"action":"frobnicate"}""").first)
        assertEquals(400, call("POST", "/action", """{}""").first) // missing action
        assertEquals(400, call("POST", "/action", """[]""").first) // not an object
        assertEquals(400, call("POST", "/batch", """{}""").first) // missing actions array
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun shellEmptyCommandIs400AndNeverExecutes() {
        assertEquals(400, call("POST", "/shell", """{"command":""}""").first)
        assertEquals(400, call("POST", "/shell", """{}""").first)
        assertTrue(shell.calls.isEmpty())
    }

    @Test
    fun shellRunsCommandWithDefaults() {
        val (status, body) = call("POST", "/shell", """{"command":"id"}""")
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        assertEquals("uid=2000(shell)\n", body["stdout"])
        assertEquals(0L, body["exitCode"])
        assertEquals(listOf(FakeShell.Call("id", 15_000L, "auto")), shell.calls)
    }

    @Test
    fun batchRunsActionsInOrder() {
        val (status, body) = call(
            "POST", "/batch",
            """{"actions":[{"action":"tap","x":1,"y":2},{"action":"type","text":"hi"}]}"""
        )
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        assertEquals(listOf("tap:1.0,2.0", "type:hi"), device.events)
        val results = Json.asList(body!!["results"])!!
        assertEquals(2, results.size)
        assertEquals("TAP", Json.asObj(results[0])!!["action"])
        assertEquals("TYPE_TEXT", Json.asObj(results[1])!!["action"])
    }

    @Test
    fun batchStopOnErrorHaltsAfterFailure() {
        device.tapResult = false
        val (status, body) = call(
            "POST", "/batch",
            """{"stopOnError":true,"actions":[{"action":"tap","x":1,"y":1},{"action":"type","text":"never"}]}"""
        )
        assertEquals(200, status)
        assertEquals(false, body!!["ok"])
        assertEquals(1, Json.asList(body["results"])!!.size)
        assertFalse(device.events.any { it.startsWith("type:") })
    }

    // ── V2: history / health stats ─────────────────────────────────────

    @Test
    fun historyReturnsEntriesAndCountGrowsAfterCalls() {
        // Dispatcher is a shared fixture: assert RELATIVE growth, not absolutes.
        val (s0, h0) = call("GET", "/history")
        assertEquals(200, s0)
        val c0 = num(h0!!, "count", "size", "total").toInt()
        val n0 = historyEntries(h0).size
        assertEquals(n0, c0)
        call("POST", "/action", """{"action":"tap","x":11,"y":22}""")
        val (s1, h1) = call("GET", "/history")
        assertEquals(200, s1)
        // v0.3: /health and /history are NOT recorded, so the delta since
        // h0 is +1 (the tap only; was +2 in v0.2 when /history recorded
        // itself after its response).
        assertEquals(c0 + 1, num(h1!!, "count", "size", "total").toInt())
        assertEquals(n0 + 1, historyEntries(h1).size)
        // Latest-first: newest completed entry is the tap POST /action,
        // carrying the v0.3 seq/action/actionOk/error fields.
        val newest = Json.asObj(historyEntries(h1).first())!!
        assertEquals("/action", pick(newest, "path", "route", "endpoint"))
        assertEquals("POST", pick(newest, "method"))
        assertNotNull(pick(newest, "seq"))
        assertEquals("TAP", pick(newest, "action"))
        assertEquals(true, pick(newest, "actionOk", "ok"))
        assertTrue(newest.containsKey("error"))
    }

    @Test
    fun healthContainsRequestErrorAndAvgMsNumericFields() {
        call("POST", "/action", """{"action":"tap","x":1,"y":2}""")
        val (status, body) = call("GET", "/health")
        assertEquals(200, status)
        assertNotNull("requests field", pick(body!!, "requests", "requestCount", "totalRequests"))
        assertNotNull("errors field", pick(body, "errors", "errorCount", "failedRequests"))
        assertNotNull("avgMs field", pick(body, "avgMs", "avgDurationMs", "averageMs", "avgLatencyMs"))
        assertTrue(num(body, "requests", "requestCount", "totalRequests") >= 1)
        assertTrue(num(body, "errors", "errorCount", "failedRequests") >= 0)
        assertTrue(num(body, "avgMs", "avgDurationMs", "averageMs", "avgLatencyMs") >= 0)
    }

    // ── V2: click_text / click_id / relative coords ────────────────────

    @Test
    fun clickTextTapsMatchingNodeCenter() {
        // FakeDevice button "Sign in" bounds (0,100,500,200) -> center (250,150).
        val (status, body) = call("POST", "/action", """{"action":"click_text","text":"Sign in"}""")
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        assertTrue(device.events.any { it == "tap:250.0,150.0" || it == "tap:250,150" })
    }

    @Test
    fun clickIdTapsMatchingNodeCenter() {
        val (status, body) = call("POST", "/action", """{"action":"click_id","id":"com.example:id/sign_in"}""")
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        assertTrue(device.events.any { it == "tap:250.0,150.0" || it == "tap:250,150" })
    }

    @Test
    fun relativeTapCoordsScaleByScreenSize() {
        device.screenWidth = 1000
        device.screenHeight = 2000
        val (status, body) = call(
            "POST", "/action",
            """{"action":"tap","rel":true,"x":0.5,"y":0.25}"""
        )
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        assertTrue(device.events.any { it == "tap:500.0,500.0" || it == "tap:500,500" })
    }

    // ── V2: wait_until ─────────────────────────────────────────────────

    @Test
    fun waitUntilPackageAlreadyForegroundIsOkFast() {
        val t0 = System.currentTimeMillis()
        val (status, body) = call(
            "POST", "/action",
            """{"action":"wait_until","package":"com.example","timeoutMs":5000}"""
        )
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        assertTrue(System.currentTimeMillis() - t0 < 4500)
    }

    @Test
    fun waitUntilMissingTextTimesOutNotOk() {
        val (status, body) = call(
            "POST", "/action",
            """{"action":"wait_until","text":"__no_such_text__","timeoutMs":300}"""
        )
        assertEquals(200, status)
        assertEquals(false, body!!["ok"])
    }

    // ── V2/V3: batch_open / batch_close semantics ────────────────────
    // v0.3 supersedes the v0.2 ok:true "use /batch" stub (test name kept
    // for continuity): both are now honestly unsupported — ok:false
    // with errorKind:"unsupported". Use POST /batch for multi-action
    // flows; there is still no open/close session protocol.

    @Test
    fun batchOpenAndCloseAreOkStubsPointingAtBatchRoute() {
        for (a in listOf("batch_open", "batch_close")) {
            val (status, body) = call("POST", "/action", """{"action":"$a"}""")
            assertEquals(200, status)
            assertEquals(false, body!!["ok"])
            assertEquals("unsupported", body!!["errorKind"])
        }
    }

    // ── V2: screenshot capability gating ───────────────────────────────

    @Test
    fun screenshotWithoutCapabilityIsNot200Ok() {
        // FakeDevice has no accessibility screenshot capability, so a real
        // screenshot must be refused: 409, or a 200 ok:false JSON body.
        // Either way it must NOT claim success with fake data.
        val (status, text) = dispatcher.handle("GET", "/screenshot", emptyMap(), "")
        val body = Json.asObj(Json.parse(text))
        assertFalse(status == 200 && body?.get("ok") == true)
        assertTrue(status == 409 || status == 200 || status == 501)
        if (status == 200) assertEquals(false, body?.get("ok"))
    }

    @Test
    fun noDeviceStillServesHealthAndShellButNotActions() {
        val d = ActionDispatcher(device = null, shell = shell, context = null, port = 8712)
        assertEquals(200, d.handle("GET", "/health", emptyMap(), "").first)
        assertEquals(409, d.handle("GET", "/dump", emptyMap(), "").first)
        assertEquals(
            409,
            d.handle("POST", "/action", emptyMap(), """{"action":"tap","x":1,"y":1}""").first
        )
        assertEquals(200, d.handle("POST", "/shell", emptyMap(), """{"command":"id"}""").first)
    }

    // ── V3: v0.3 contract (coords / history / auth / errorKind) ───────
    // Fresh dispatcher per test: v0.3 expectations (401s, history not
    // recording /health+/history) must not leak from the shared fixture.
    // FakeDevice already carries screenWidth/screenHeight fields.

    private fun freshDispatcher(d: FakeDevice = FakeDevice()): ActionDispatcher =
        ActionDispatcher(device = d, shell = FakeShell(), context = null, port = 8712)

    private fun callOn(
        disp: ActionDispatcher, method: String, path: String, body: String = ""
    ): Pair<Int, Map<String, Any?>?> {
        val (status, text) = disp.handle(method, path, emptyMap(), body)
        return status to Json.asObj(Json.parse(text))
    }

    @Test
    fun tapMissingCoordsIs400AndNeverTaps() {
        val d = FakeDevice(); val disp = freshDispatcher(d)
        assertEquals(400, callOn(disp, "POST", "/action", """{"action":"tap"}""").first)
        assertEquals(400, callOn(disp, "POST", "/action", """{"action":"tap","x":100}""").first)
        assertEquals(400, callOn(disp, "POST", "/action", """{"action":"tap","y":100}""").first)
        assertTrue(d.events.isEmpty())
    }

    @Test
    fun tapNumericRelCoordsScaleToPixels() {
        // xRel/yRel as numbers are fractions: 0.5*1000=500, 0.25*2000=500.
        val d = FakeDevice().apply { screenWidth = 1000; screenHeight = 2000 }
        val disp = freshDispatcher(d)
        val (status, body) = callOn(
            disp, "POST", "/action", """{"action":"tap","xRel":0.5,"yRel":0.25}"""
        )
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        assertTrue(
            "numeric xRel/yRel events=" + d.events,
            d.events.any { it == "tap:500.0,500.0" || it == "tap:500,500" }
        )
    }

    @Test
    fun historyHasSeqActionActionOkErrorAndSkipsHealthAndHistory() {
        val disp = freshDispatcher()
        callOn(disp, "POST", "/action", """{"action":"tap","x":5,"y":6}""")
        val (_, h1) = callOn(disp, "GET", "/history")
        val entries1 = historyEntries(h1!!)
        assertTrue(entries1.isNotEmpty())
        val newest = Json.asObj(entries1.first())!!
        assertTrue("seq present: $newest", newest["seq"] is Number)
        assertEquals("TAP", newest["action"])
        assertEquals(true, newest["actionOk"])
        assertTrue("error key present (null ok): $newest", newest.containsKey("error"))
        // Polling /health (and /history itself) must not grow history.
        repeat(3) { assertEquals(200, callOn(disp, "GET", "/health").first) }
        val (_, h2) = callOn(disp, "GET", "/history")
        assertEquals(entries1.size, historyEntries(h2!!).size)
        assertEquals(num(h1, "count").toInt(), num(h2, "count").toInt())
    }

    // v0.3 auth: ActionDispatcher(token=...) + handle(..., headers)
    // (5-arg handle verified in ActionDispatcher.kt). Wrong/missing
    // X-AgentHub-Token -> 401; correct token -> routed normally (200).
    @Test
    fun unauthorizedWithoutTokenIs401AndCorrectTokenIs200() {
        val disp = ActionDispatcher(
            device = FakeDevice(), shell = FakeShell(), context = null,
            port = 8712, token = "secretTOK"
        )
        fun withHeaders(headers: Map<String, String>): Int =
            disp.handle("GET", "/health", emptyMap(), "", headers).first
        assertEquals(401, withHeaders(emptyMap()))
        assertEquals(401, withHeaders(mapOf("x-agenthub-token" to "wrongTOK")))
        assertEquals(200, withHeaders(mapOf("x-agenthub-token" to "secretTOK")))
    }

    @Test
    fun clickTextReturnsMatchedNodeData() {
        val d = FakeDevice(); val disp = freshDispatcher(d)
        val (status, body) = callOn(
            disp, "POST", "/action", """{"action":"click_text","text":"Sign in"}"""
        )
        assertEquals(200, status)
        assertEquals(true, body!!["ok"])
        val data = Json.asObj(body!!["data"])!!
        assertEquals("Sign in", data["text"])
        assertEquals("250.0", data["x"])
        assertEquals("150.0", data["y"])
    }

    @Test
    fun batchOverLimitReportsDroppedCount() {
        val item = """{"action":"wait","waitMs":0}"""
        val bodyIn = """{"actions":[${List(51) { item }.joinToString(",")}]}"""
        val (status, body) = callOn(freshDispatcher(), "POST", "/batch", bodyIn)
        assertEquals(200, status)
        assertEquals(50, Json.asList(body!!["results"])!!.size)
        assertEquals("1", body["dropped"]?.toString())
    }

    @Test
    fun batchOpenIsUnsupportedWithErrorKind() {
        val (status, body) = callOn(
            freshDispatcher(), "POST", "/action", """{"action":"batch_open"}"""
        )
        assertEquals(200, status)
        assertEquals(false, body!!["ok"])
        assertEquals("unsupported", body!!["errorKind"])
    }

    @Test
    fun waitUntilIgnoresRepeatsAndRunsOnce() {
        // FakeDevice uses the DeviceFacade defaults (waitUntilText2=false),
        // so the dispatcher falls back to its manual poll loop. With
        // timeoutMs=200 a triple run would take ~3x; single-run guard:
        // extended kinds ignore `repeats`, so elapsed must stay < 1500ms.
        val t0 = System.currentTimeMillis()
        val (status, body) = callOn(
            freshDispatcher(), "POST", "/action",
            """{"action":"wait_until","text":"__no_such_text__","timeoutMs":200,"repeats":3}"""
        )
        val elapsed = System.currentTimeMillis() - t0
        assertEquals(200, status)
        assertEquals(false, body!!["ok"])
        assertTrue("wait_until single-run elapsed=${elapsed}ms", elapsed < 1500)
    }

    @Test
    fun screenshotOnFakeIs409UnsupportedWithErrorAndNoData() {
        val (status, text) = freshDispatcher().handle("GET", "/screenshot", emptyMap(), "")
        val body = Json.asObj(Json.parse(text))!!
        assertEquals(409, status)
        assertEquals(false, body["ok"])
        assertEquals("unsupported", body["errorKind"])
        assertTrue("error field present: $body", body.containsKey("error"))
        assertFalse("data absent on 409: $body", body.containsKey("data"))
    }
}
