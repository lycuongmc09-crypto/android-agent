package dev.agenthub.core

import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Local (app-sandbox uid) shell. Used directly, and as the fallback when
 * Shizuku is unavailable or its user service is not bound yet.
 * Never throws: any failure is reported as a ShellResult with exitCode -1.
 */
object LocalShell : ShellFacade {

    override fun exec(command: String, timeoutMs: Long, via: String): ShellResult {
        return try {
            execProcess(command, timeoutMs.coerceIn(100L, Limits.MAX_SHELL_TIMEOUT_MS))
        } catch (t: Throwable) {
            ShellResult(
                stdout = "",
                stderr = t.message ?: t.toString(),
                exitCode = -1,
                timedOut = false,
                via = "local"
            )
        }
    }

    private fun execProcess(command: String, timeoutMs: Long): ShellResult {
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
            return ShellResult(truncate(stdout), truncate(stderr), -1, timedOut = true, via = "local")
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
            return ShellResult(truncate(stdout), truncate(stderr), -1, timedOut = true, via = "local")
        }

        joinQuietly(outThread)
        joinQuietly(errThread)
        val exitCode = try {
            proc.exitValue()
        } catch (e: IllegalThreadStateException) {
            -1
        }
        return ShellResult(truncate(stdout), truncate(stderr), exitCode, timedOut = false, via = "local")
    }

    // Reads to EOF on its own thread (stdout/stderr drained concurrently, so a
    // process filling one pipe cannot deadlock the other). Keeps only the
    // first Limits.MAX_OUTPUT_CHARS but always consumes the rest.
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
