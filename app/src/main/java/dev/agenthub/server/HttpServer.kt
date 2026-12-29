package dev.agenthub.server

import dev.agenthub.core.Json
import dev.agenthub.core.Limits
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicLong

/**
 * Minimal HTTP/1.1 server bound to loopback only (127.0.0.1).
 * One cached-pool worker per connection; keep-alive is supported by
 * looping on the same socket until the client closes or asks to close.
 */
class HttpServer(
    port: Int = Limits.PORT_DEFAULT,
    private val handler: (method: String, path: String, query: Map<String, String>, body: String, headers: Map<String, String>) -> Pair<Int, String>
) {
    // Legacy 4-arg handler (same name/types for named-arg callers): wrapped
    // into the 5-arg primary, ignoring headers. Delegation runs before the
    // primary properties below are initialized, so the lambda is passed
    // inline rather than assigned in a secondary-constructor body.
    constructor(
        port: Int = Limits.PORT_DEFAULT,
        handler: (method: String, path: String, query: Map<String, String>, body: String) -> Pair<Int, String>
    ) : this(port, { method, path, query, body, _headers -> handler(method, path, query, body) })

    private val requestedPort: Int = port

    /** Actual bound port once started; the requested port before that. */
    val port: Int
        get() = serverSocket?.localPort ?: requestedPort

    val isRunning: Boolean
        get() = running

    private val count = AtomicLong(0)
    private val lastMs = AtomicLong(0)

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var pool: java.util.concurrent.ExecutorService? = null

    private val lock = Any()
    private val openSockets: MutableSet<Socket> =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

    fun start() {
        synchronized(lock) {
            if (running) return
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), requestedPort), BACKLOG)
            val executor = Executors.newCachedThreadPool(object : ThreadFactory {
                private var n = 0
                override fun newThread(r: Runnable): Thread {
                    n += 1
                    return Thread(r, "agenthub-http-$n").apply { isDaemon = true }
                }
            })
            serverSocket = ss
            pool = executor
            running = true
            val t = Thread({ acceptLoop(ss, executor) }, "agenthub-http-accept")
            t.isDaemon = true
            t.start()
        }
    }

    fun stop() {
        val ss: ServerSocket?
        val executor: java.util.concurrent.ExecutorService?
        synchronized(lock) {
            if (!running && serverSocket == null) return
            running = false
            ss = serverSocket
            executor = pool
            serverSocket = null
            pool = null
        }
        // Close listeners/clients first so blocked accept()/read() calls unblock.
        try { ss?.close() } catch (_: IOException) {}
        for (s in openSockets) {
            try { s.close() } catch (_: IOException) {}
        }
        openSockets.clear()
        executor?.shutdownNow()
    }

    fun requestCount(): Long = count.get()

    fun lastRequestMs(): Long = lastMs.get()

    private fun acceptLoop(ss: ServerSocket, executor: java.util.concurrent.ExecutorService) {
        while (running) {
            val socket = try {
                ss.accept()
            } catch (e: IOException) {
                if (!running || ss.isClosed) break
                continue
            }
            try {
                socket.tcpNoDelay = true
            } catch (_: IOException) {}
            openSockets.add(socket)
            try {
                executor.execute { handleConnection(socket) }
            } catch (_: RuntimeException) {
                // Pool shut down mid-accept (stop racing): drop the socket.
                openSockets.remove(socket)
                try { socket.close() } catch (_: IOException) {}
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            while (running) {
                if (!handleOneRequest(socket, input, output)) break
            }
        } catch (_: IOException) {
            // Client went away mid-request; nothing useful to send back.
        } finally {
            openSockets.remove(socket)
            try { socket.close() } catch (_: IOException) {}
        }
    }

    /** @return true to keep the connection open for the next request. */
    private fun handleOneRequest(
        socket: Socket,
        input: BufferedInputStream,
        output: BufferedOutputStream
    ): Boolean {
        // Tolerate leading blank lines (some clients emit one before a request).
        var requestLine: String? = null
        while (requestLine == null) {
            val line = readLine(input) ?: return false // EOF: client closed idle keep-alive.
            if (line.isNotEmpty()) requestLine = line
        }
        val parts = requestLine.split(" ")
        if (parts.size < 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            writeResponse(output, 400, errorBody("bad request line"), keepAlive = false, headOnly = false)
            markCompleted()
            return false
        }
        val rawMethod = parts[0].uppercase(Locale.ROOT)
        val target = parts[1]
        val version = if (parts.size >= 3) parts[2] else "HTTP/1.1"

        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return false
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            val prev = headers[name]
            headers[name] = if (prev == null) value else "$prev, $value"
        }

        val connectionHeader = headers["connection"].orEmpty()
        var keepAlive = when {
            connectionHeader.contains("close", ignoreCase = true) -> false
            connectionHeader.contains("keep-alive", ignoreCase = true) -> true
            version.equals("HTTP/1.0", ignoreCase = true) -> false
            else -> true
        }

        // Chunked request bodies are not supported.
        val transferEncoding = headers["transfer-encoding"].orEmpty()
        if (transferEncoding.contains("chunked", ignoreCase = true)) {
            writeResponse(output, 411, errorBody("chunked transfer encoding not supported"), keepAlive = false, headOnly = false)
            markCompleted()
            return false
        }

        val contentLengthHeader = headers["content-length"]
        var contentLength = 0
        if (contentLengthHeader != null) {
            val parsed = contentLengthHeader.trim().toLongOrNull()
            if (parsed == null || parsed < 0) {
                writeResponse(output, 400, errorBody("invalid content-length"), keepAlive = false, headOnly = false)
                markCompleted()
                return false
            }
            if (parsed > Limits.MAX_BODY_BYTES) {
                writeResponse(output, 413, errorBody("request body too large"), keepAlive = false, headOnly = false)
                markCompleted()
                return false
            }
            contentLength = parsed.toInt()
        }

        val bodyBytes = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(bodyBytes, read, contentLength - read)
            if (n < 0) return false // EOF mid-body: cannot resync.
            read += n
        }
        val body = String(bodyBytes, Charsets.UTF_8)

        val qIndex = target.indexOf('?')
        val path = if (qIndex >= 0) target.substring(0, qIndex) else target
        val queryString = if (qIndex >= 0) target.substring(qIndex + 1) else ""
        val query = parseQuery(queryString)

        val isHead = rawMethod == "HEAD"
        val method = if (isHead) "GET" else rawMethod

        val (status, responseBody) = try {
            handler(method, path, query, body, headers)
        } catch (e: Exception) {
            500 to errorBody(e.message ?: e.javaClass.simpleName ?: "internal error")
        }

        if (!socket.isConnected || socket.isClosed) keepAlive = false
        writeResponse(output, status, responseBody, keepAlive = keepAlive, headOnly = isHead)
        markCompleted()
        return keepAlive
    }

    private fun markCompleted() {
        count.incrementAndGet()
        lastMs.set(System.currentTimeMillis())
    }

    private fun errorBody(message: String): String =
        Json.obj("ok" to false, "error" to message)

    private fun writeResponse(
        output: BufferedOutputStream,
        status: Int,
        body: String,
        keepAlive: Boolean,
        headOnly: Boolean
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        if (!headOnly) output.write(bodyBytes)
        output.flush()
    }

    private fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        201 -> "Created"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        500 -> "Internal Server Error"
        else -> "Status"
    }

    /** Reads one CRLF/LF-terminated line as ISO-8859-1 (byte-preserving). Null on EOF. */
    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var b = input.read()
        if (b < 0) return null
        while (b >= 0) {
            if (b == '\n'.code) break
            buf.write(b)
            if (buf.size() > MAX_LINE_BYTES) {
                // Overlong line: return what we have; caller will 400/close on garbage.
                break
            }
            b = input.read()
        }
        var bytes = buf.toByteArray()
        if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
            bytes = bytes.copyOf(bytes.size - 1)
        }
        return String(bytes, Charsets.ISO_8859_1)
    }

    private fun parseQuery(queryString: String): Map<String, String> {
        if (queryString.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in queryString.split("&")) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq < 0) {
                result[urlDecode(pair)] = ""
            } else {
                result[urlDecode(pair.substring(0, eq))] = urlDecode(pair.substring(eq + 1))
            }
        }
        return result
    }

    /** URL-decodes %XX sequences (as UTF-8 bytes) and '+' to space. Bad % kept literal. */
    private fun urlDecode(s: String): String {
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) return s
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '+' -> {
                    out.write(' '.code)
                    i++
                }
                c == '%' && i + 2 < s.length -> {
                    val hi = hexValue(s[i + 1])
                    val lo = hexValue(s[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                    } else {
                        out.write('%'.code)
                        i++
                    }
                }
                else -> {
                    // Raw line bytes were decoded ISO-8859-1, so code < 256 here.
                    out.write(c.code)
                    i++
                }
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private companion object {
        const val BACKLOG = 50
        const val MAX_LINE_BYTES = 64 * 1024
    }
}
