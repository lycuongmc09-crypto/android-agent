package dev.agenthub.shizuku

import android.content.Context
import dev.agenthub.core.Limits
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Shizuku user service: runs in the Shizuku process (shell uid 2000 or root),
 * so commands executed here get elevated identity. Self-contained on purpose:
 * this class must not rely on app-process singletons, so the process logic
 * below mirrors LocalShell rather than calling into the app process.
 *
 * Shizuku v13 instantiates user services reflectively, trying a
 * (Context) constructor first, then the no-arg one — provide both.
 */
class ShellUserService : IShellService.Stub {

    constructor() : super()

    constructor(context: Context) : super() {
        // Context is unused; present only for Shizuku's reflective lookup.
    }

    override fun exec(command: String, timeoutMillis: Long): ExecResult {
        val timeout = timeoutMillis.coerceIn(100L, Limits.MAX_SHELL_TIMEOUT_MS)
        return try {
            execProcess(command, timeout)
        } catch (t: Throwable) {
            ExecResult().apply {
                stdout = ""
                stderr = t.message ?: t.toString()
                exitCode = -1
                timedOut = false
                via = "shizuku"
            }
        }
    }

    override fun ping(): String = "pong"

    override fun destroy() {
        System.exit(0)
    }

    private fun execProcess(command: String, timeoutMs: Long): ExecResult {
        val proc = ProcessBuilder("sh", "-c", command).start()

        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val outThread = Thread { drain(proc.inputStream, stdout) }
        val errThread = Thread { drain(proc.errorStream, stderr) }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()

        val finished = try {
            proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            proc.destroyForcibly()
            joinQuietly(outThread)
            joinQuietly(errThread)
            return result(truncate(stdout), truncate(stderr), -1, timedOut = true)
        }

        if (!finished) {
            proc.destroyForcibly()
            try {
                proc.waitFor(500, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            joinQuietly(outThread)
            joinQuietly(errThread)
            return result(truncate(stdout), truncate(stderr), -1, timedOut = true)
        }

        joinQuietly(outThread)
        joinQuietly(errThread)
        val exitCode = try {
            proc.exitValue()
        } catch (e: IllegalThreadStateException) {
            -1
        }
        return result(truncate(stdout), truncate(stderr), exitCode, timedOut = false)
    }

    private fun result(out: String, err: String, code: Int, timedOut: Boolean): ExecResult =
        ExecResult().apply {
            stdout = out
            stderr = err
            exitCode = code
            this.timedOut = timedOut
            via = "shizuku"
        }

    // Same concurrent-drain discipline as LocalShell.drain: separate threads
    // per stream, output capped at Limits.MAX_OUTPUT_CHARS, rest discarded.
    private fun drain(stream: InputStream, out: StringBuilder) {
        try {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    synchronized(out) {
                        val room = Limits.MAX_OUTPUT_CHARS - out.length
                        if (room > 0) {
                            out.append(buf, 0, minOf(n, room))
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            // Stream closed on destroy; whatever was captured stands.
        }
    }

    private fun truncate(sb: StringBuilder): String = synchronized(sb) {
        if (sb.length > Limits.MAX_OUTPUT_CHARS) sb.substring(0, Limits.MAX_OUTPUT_CHARS)
        else sb.toString()
    }

    private fun joinQuietly(t: Thread) {
        try {
            t.join(1000)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
