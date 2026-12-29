package dev.agenthub.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import dev.agenthub.core.AgentAccessibilityService
import dev.agenthub.core.DeviceFacade
import dev.agenthub.core.DeviceStatus
import dev.agenthub.core.FindQuery
import dev.agenthub.core.Limits
import dev.agenthub.core.ShellFacade
import dev.agenthub.core.ShellResult
import dev.agenthub.core.ShizukuShell
import dev.agenthub.core.UiNode
import dev.agenthub.core.WindowInfo
import dev.agenthub.ui.MainActivity
import java.security.SecureRandom
import rikka.shizuku.Shizuku

/**
 * Foreground service hosting the loopback HTTP control server (127.0.0.1:8712).
 * POST_NOTIFICATIONS is requested at runtime from MainActivity; the service
 * only posts the (low-importance) running notification.
 */
class AgentHubService : Service() {

    override fun onCreate() {
        super.onCreate()
        if (authToken.isBlank()) authToken = generateAuthToken()
        createChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                buildNotification(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            server?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "error stopping http server", t)
        }
        server = null
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AgentHub",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "AgentHub local control server"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openApp = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            NOTIF_ID,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("AgentHub running")
            .setContentText("Local control server on 127.0.0.1:$PORT")
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
    }

    private fun startServer() {
        if (server != null) return
        try {
            val shell: ShellFacade = try {
                ShizukuShell(applicationContext)
            } catch (t: Throwable) {
                Log.w(TAG, "ShizukuShell unavailable, using fallback shell", t)
                UnavailableShell
            }
            val dispatcher = ActionDispatcher(
                device = LiveDevice(applicationContext),
                shell = shell,
                context = applicationContext,
                token = authToken
            )
            val http = HttpServer(port = PORT, handler = dispatcher::handle)
            http.start()
            server = http
        } catch (t: Throwable) {
            Log.e(TAG, "failed to start http server on $PORT", t)
            server = null
        }
    }

    companion object {
        private const val TAG = "AgentHubService"
        const val CHANNEL_ID = "agenthub"
        const val NOTIF_ID = 8712
        const val PORT = Limits.PORT_DEFAULT

        @Volatile
        var server: HttpServer? = null

        // Token shown only on the device UI (loopback threat model; /status
        // does NOT expose it — other apps with INTERNET cannot read it there).
        @Volatile
        var authToken: String = ""

        fun generateAuthToken(): String {
            val bytes = ByteArray(Limits.TOKEN_BYTES)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

/** Returned when ShizukuShell cannot be constructed (Shizuku app absent/dead). */
private object UnavailableShell : ShellFacade {
    override fun exec(command: String, timeoutMs: Long, via: String): ShellResult =
        ShellResult(
            stdout = "",
            stderr = "shell unavailable (Shizuku not available)",
            exitCode = -1,
            via = via
        )
}

/**
 * Delegating [DeviceFacade]: re-reads [AgentAccessibilityService.instance] on
 * every call (the service binds late / can be restarted), and returns
 * defaults/false when accessibility is off instead of crashing.
 */
private class LiveDevice(context: Context) : DeviceFacade {

    private val appContext: Context = context.applicationContext

    private fun delegate(): DeviceFacade? = try {
        AgentAccessibilityService.instance
    } catch (t: Throwable) {
        null
    }

    override fun status(): DeviceStatus = try {
        delegate()?.status() ?: defaultStatus()
    } catch (t: Throwable) {
        defaultStatus()
    }

    override fun dumpTree(): WindowInfo = try {
        delegate()?.dumpTree() ?: WindowInfo()
    } catch (t: Throwable) {
        WindowInfo()
    }

    override fun find(query: FindQuery): List<UiNode> = try {
        delegate()?.find(query) ?: emptyList()
    } catch (t: Throwable) {
        emptyList()
    }

    override fun tap(x: Float, y: Float): Boolean = call { it.tap(x, y) }

    override fun longPress(x: Float, y: Float, durationMs: Long): Boolean =
        call { it.longPress(x, y, durationMs) }

    override fun doubleTap(x: Float, y: Float): Boolean = call { it.doubleTap(x, y) }

    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean =
        call { it.swipe(x1, y1, x2, y2, durationMs) }

    override fun typeText(text: String): Boolean = call { it.typeText(text) }

    override fun setTextOnFocused(text: String): Boolean = call { it.setTextOnFocused(text) }

    override fun key(code: String): Boolean = call { it.key(code) }

    override fun globalAction(name: String): Boolean = call { it.globalAction(name) }

    override fun launch(packageName: String): Boolean = call { it.launch(packageName) }

    override fun clickNodeResult(query: FindQuery): Pair<Boolean, UiNode?> = try {
        delegate()?.clickNodeResult(query) ?: (false to null)
    } catch (t: Throwable) {
        false to null
    }

    override fun scrollNode2(query: FindQuery, forward: Boolean, steps: Int): Boolean =
        call { it.scrollNode2(query, forward, steps) }

    override fun scrollToText2(text: String, maxSwipes: Int): Boolean =
        call { it.scrollToText2(text, maxSwipes) }

    override fun pinch2(cx: Float, cy: Float, scale: Float, durationMs: Long): Boolean =
        call { it.pinch2(cx, cy, scale, durationMs) }

    override fun drag2(x1: Float, y1: Float, x2: Float, y2: Float, holdMs: Long, moveMs: Long): Boolean =
        call { it.drag2(x1, y1, x2, y2, holdMs, moveMs) }

    override fun waitUntilText2(text: String, timeoutMs: Long, pollMs: Long): Boolean =
        call { it.waitUntilText2(text, timeoutMs, pollMs) }

    override fun waitUntilPackage2(pkg: String, timeoutMs: Long, pollMs: Long): Boolean =
        call { it.waitUntilPackage2(pkg, timeoutMs, pollMs) }

    override fun screenshotBytes(): ByteArray? = try {
        delegate()?.screenshotBytes()
    } catch (t: Throwable) {
        null
    }

    private inline fun call(block: (DeviceFacade) -> Boolean): Boolean = try {
        delegate()?.let(block) ?: false
    } catch (t: Throwable) {
        false
    }

    private fun defaultStatus(): DeviceStatus {
        val metrics = appContext.resources.displayMetrics
        val shizukuAvailable = try {
            Shizuku.pingBinder()
        } catch (t: Throwable) {
            false
        }
        val shizukuAuthorized = shizukuAvailable && try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (t: Throwable) {
            false
        }
        return DeviceStatus(
            accessibilityOn = false,
            shizukuAvailable = shizukuAvailable,
            shizukuAuthorized = shizukuAuthorized,
            shizukuUid = if (shizukuAuthorized) {
                try {
                    Shizuku.getUid()
                } catch (t: Throwable) {
                    -1
                }
            } else {
                -1
            },
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            density = metrics.density,
            sdkInt = Build.VERSION.SDK_INT,
            serverPort = AgentHubService.PORT,
            uptimeMs = SystemClock.uptimeMillis()
        )
    }
}
