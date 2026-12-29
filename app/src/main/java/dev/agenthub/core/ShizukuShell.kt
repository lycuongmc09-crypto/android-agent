package dev.agenthub.core

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import dev.agenthub.shizuku.IShellService
import dev.agenthub.shizuku.ShellUserService
import rikka.shizuku.Shizuku

/**
 * Shell via the Shizuku user service (elevated uid) when bound, otherwise the
 * local app-sandbox shell. Every Shizuku call is guarded: the binder can be
 * dead/absent (Shizuku not installed or not running), which surfaces as
 * IllegalStateException from the Shizuku API. Never throws.
 *
 * Binding is lazy: triggered on binder-received and on demand from exec().
 * bindUserService is asynchronous, so the first exec(s) before
 * onServiceConnected fall back to LocalShell.
 */
class ShizukuShell(private val context: Context) : ShellFacade {

    @Volatile
    private var service: IShellService? = null

    private val bindLock = Any()

    @Volatile
    private var bindInFlight = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            synchronized(bindLock) {
                bindInFlight = false
                service = if (binder != null) {
                    try {
                        IShellService.Stub.asInterface(binder)
                    } catch (e: Exception) {
                        null
                    }
                } else {
                    null
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(bindLock) {
                service = null
                bindInFlight = false
            }
        }
    }

    init {
        try {
            Shizuku.addBinderReceivedListener {
                tryBind()
            }
        } catch (e: Exception) {
            // Binder absent: exec() will fall back to LocalShell.
        }
        // Binder may already have been received before this shell was created
        // (non-sticky listener), so also try an immediate bind.
        tryBind()
    }

    override fun exec(command: String, timeoutMs: Long, via: String): ShellResult {
        return try {
            if (via != "local") {
                val svc = service ?: run {
                    tryBind()
                    service
                }
                if (svc != null) {
                    try {
                        val r = svc.exec(command, timeoutMs.coerceIn(100L, Limits.MAX_SHELL_TIMEOUT_MS))
                        if (r != null) {
                            return ShellResult(
                                stdout = r.stdout ?: "",
                                stderr = r.stderr ?: "",
                                exitCode = r.exitCode,
                                timedOut = r.timedOut,
                                via = "shizuku"
                            )
                        }
                    } catch (e: Exception) {
                        // Binder died mid-call: drop the stale service and
                        // retry bind for next time, then local fallback.
                        synchronized(bindLock) {
                            if (service === svc) service = null
                        }
                    }
                }
            }
            LocalShell.exec(command, timeoutMs, "local")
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

    /** True when the Shizuku binder is alive (app may talk to Shizuku). */
    fun isAvailable(): Boolean = try {
        Shizuku.pingBinder()
    } catch (e: Exception) {
        false
    }

    /** Uid of the Shizuku server process (2000 shell / 0 root), or -1. */
    fun uid(): Int = try {
        if (isAvailable()) Shizuku.getUid() else -1
    } catch (e: Exception) {
        -1
    }

    fun requestPermission(code: Int) {
        try {
            Shizuku.requestPermission(code)
        } catch (e: Exception) {
            // Binder dead/absent: nothing to request from.
        }
    }

    private fun tryBind() {
        try {
            synchronized(bindLock) {
                if (service != null || bindInFlight) return
                bindInFlight = true
            }
            val args = Shizuku.UserServiceArgs(
                ComponentName(context, ShellUserService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("shell")
                .debuggable(true)
                .version(SERVICE_VERSION)
            Shizuku.bindUserService(args, connection)
        } catch (e: Exception) {
            synchronized(bindLock) { bindInFlight = false }
        }
    }

    private companion object {
        const val SERVICE_VERSION = 1
    }
}
