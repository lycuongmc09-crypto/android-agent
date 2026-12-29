package dev.agenthub.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.agenthub.core.AgentAccessibilityService
import dev.agenthub.server.AgentHubService
import rikka.shizuku.Shizuku

/** Framework Views only, built programmatically (no XML layouts, no AndroidX). */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var toggleButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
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
        val serverOn = AgentHubService.server != null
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
            append("\nServer (127.0.0.1:8712): ")
            append(if (serverOn) "running" else "stopped")
            append("\nShizuku available: ")
            append(if (shizukuAvailable) "yes" else "no")
            append("\nShizuku authorized: ")
            append(if (shizukuAuthorized) "yes" else "no")
        }
        if (::toggleButton.isInitialized) {
            toggleButton.text = if (serverOn) "Stop server" else "Start server"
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
    }
}
