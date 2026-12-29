package dev.agenthub.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.agenthub.core.AgentAccessibilityService
import java.util.Locale
import dev.agenthub.server.AgentHubService
import rikka.shizuku.Shizuku

/** Framework Views only, built programmatically (no XML layouts, no AndroidX). */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var tokenView: TextView
    private lateinit var toggleButton: Button

    private val refreshHandler = Handler(Looper.getMainLooper())

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshStatus()
            refreshHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    // (server instance, elapsedRealtime at first observation); resets when the
    // service recreates its HttpServer so uptime never goes negative.
    private var observedServer: Any? = null
    private var serverFirstSeenAtMs: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshHandler.removeCallbacks(refreshRunnable)
        refreshHandler.postDelayed(refreshRunnable, REFRESH_INTERVAL_MS)
    }

    override fun onPause() {
        refreshHandler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun buildUi(): View {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = "AgentHub"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(title, blockLp())

        statusView = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(12), 0, dp(12))
        }
        root.addView(statusView, blockLp())

        // Full token only here on-device (selectable for manual copy);
        // /status never exposes it. Truncated form also appears in statusView.
        tokenView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(tokenView, blockLp())

        root.addView(button("Copy token") {
            copyToken()
        }, blockLp())

        root.addView(button("Open Accessibility settings") {
            openAccessibilitySettings()
        }, blockLp())

        root.addView(button("Request Shizuku permission") {
            requestShizukuPermission()
        }, blockLp())

        root.addView(button("Open Shizuku") {
            openShizukuApp()
        }, blockLp())

        toggleButton = button("Start server") {
            toggleServer()
        }
        root.addView(toggleButton, blockLp())

        root.addView(button("Battery optimisation: Unrestricted") {
            openBatteryOptimizationSettings()
        }, blockLp())

        root.addView(button("Copy curl examples") {
            copyCurlExamples()
        }, blockLp())

        val instructions = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(16), 0, 0)
            text = """
                Setup:
                1. Enable the accessibility service:
                   dev.agenthub/.core.AgentAccessibilityService
                2. (Optional) Start Shizuku and grant permission above
                   for elevated shell commands.
                3. Start the server, then forward the loopback port:
                   adb forward tcp:8712 tcp:8712
                   curl http://127.0.0.1:8712/status
            """.trimIndent()
        }
        root.addView(instructions, blockLp())

        return root
    }

    private fun refreshStatus() {
        if (!::statusView.isInitialized) return
        val accessibilityOn = try {
            AgentAccessibilityService.instance != null
        } catch (t: Throwable) {
            false
        }
        val server = try {
            AgentHubService.server
        } catch (t: Throwable) {
            null
        }
        val serverOn = server != null
        val serverPort = try {
            server?.port ?: AgentHubService.PORT
        } catch (t: Throwable) {
            AgentHubService.PORT
        }
        val requestCount = try {
            server?.requestCount()
        } catch (t: Throwable) {
            null
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (server == null) {
            observedServer = null
            serverFirstSeenAtMs = 0L
        } else if (observedServer !== server) {
            observedServer = server
            serverFirstSeenAtMs = nowMs
        }
        val serverUptimeMs = if (serverOn && serverFirstSeenAtMs > 0L) {
            (nowMs - serverFirstSeenAtMs).coerceAtLeast(0L)
        } else {
            0L
        }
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

        statusView.text = buildString {
            append("Accessibility: ")
            append(if (accessibilityOn) "ON" else "OFF")
            append("\nServer (127.0.0.1:")
            append(serverPort)
            append("): ")
            append(if (serverOn) "running" else "stopped")
            append("\nServer uptime (observed): ")
            append(if (serverOn) formatUptime(serverUptimeMs) else "-")
            append("\nServer requests: ")
            append(requestCount?.toString() ?: "-")
            append("\nShizuku available: ")
            append(if (shizukuAvailable) "yes" else "no")
            append("\nShizuku authorized: ")
            append(if (shizukuAuthorized) "yes" else "no")
            append("\nAuth token: ")
            append(currentToken().takeIf { it.isNotBlank() }?.let { it.take(8) + "…" } ?: "-")
        }
        if (::tokenView.isInitialized) {
            val token = currentToken()
            tokenView.text = if (token.isBlank()) {
                "Auth token: (start server)"
            } else {
                "Auth token:\n$token"
            }
        }
        if (::toggleButton.isInitialized) {
            toggleButton.text = if (serverOn) "Stop server" else "Start server"
        }
    }

    private fun openBatteryOptimizationSettings() {
        val pkg = packageName
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$pkg"))
            )
            return
        } catch (t: Throwable) {
            // Direct request can be unavailable (missing manifest permission
            // or OEM variant); fall back to the battery-optimisation list.
        }
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (t: Throwable) {
            toast("Could not open battery settings")
        }
    }

    private fun currentToken(): String = try {
        AgentHubService.authToken
    } catch (t: Throwable) {
        ""
    }

    private fun copyToken() {
        val token = currentToken()
        if (token.isBlank()) {
            toast("Token unavailable - start server first")
            return
        }
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard == null) {
                toast("Clipboard unavailable")
                return
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("AgentHub auth token", token))
            toast("token copied")
        } catch (t: Throwable) {
            toast("Could not copy token")
        }
    }

    private fun copyCurlExamples() {
        val port = try {
            AgentHubService.server?.port ?: AgentHubService.PORT
        } catch (t: Throwable) {
            AgentHubService.PORT
        }
        // Payloads match ActionDispatcher: GET /health, POST /find {textContains,..},
        // POST /action {action:"tap",x,y}.
        val examples = """
            curl http://127.0.0.1:$port/health
            curl -X POST http://127.0.0.1:$port/find -H 'Content-Type: application/json' -d '{"textContains":"Settings","clickableOnly":true}'
            curl -X POST http://127.0.0.1:$port/action -H 'Content-Type: application/json' -d '{"action":"tap","x":500,"y":500}'
        """.trimIndent()
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard == null) {
                toast("Clipboard unavailable")
                return
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("AgentHub curl examples", examples))
            toast("curl examples copied")
        } catch (t: Throwable) {
            toast("Could not copy curl examples")
        }
    }

    private fun formatUptime(ms: Long): String {
        val totalSeconds = ms / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%dh %dm %ds", hours, minutes, seconds)
        } else if (minutes > 0L) {
            String.format(Locale.US, "%dm %ds", minutes, seconds)
        } else {
            String.format(Locale.US, "%ds", seconds)
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (t: Throwable) {
            toast("Could not open accessibility settings")
        }
    }

    private fun requestShizukuPermission() {
        try {
            Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
            toast("Shizuku permission requested")
        } catch (t: Throwable) {
            toast("Shizuku not available")
        }
        refreshStatus()
    }

    private fun openShizukuApp() {
        try {
            val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            if (launch == null) {
                toast("Shizuku app not installed")
            } else {
                startActivity(launch)
            }
        } catch (t: Throwable) {
            toast("Could not open Shizuku")
        }
    }

    private fun toggleServer() {
        val intent = Intent(this, AgentHubService::class.java)
        try {
            if (AgentHubService.server != null) {
                stopService(intent)
                toast("Server stopped")
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                toast("Server starting on 127.0.0.1:8712")
            }
        } catch (t: Throwable) {
            toast("Failed to toggle server")
        }
        // Service onCreate/onDestroy are async; give the binder a beat, then refresh.
        window.decorView.postDelayed({ refreshStatus() }, 300L)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        try {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    NOTIF_REQUEST_CODE
                )
            }
        } catch (t: Throwable) {
            // Permission prompt is best-effort; service still runs without it.
        }
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
        }

    private fun blockLp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val SHIZUKU_REQUEST_CODE = 1
        private const val NOTIF_REQUEST_CODE = 8713
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val REFRESH_INTERVAL_MS = 5_000L
    }
}
