package dev.agenthub

import android.app.Application

/**
 * Deliberately minimal: no Shizuku provider init here (multi-process hazards,
 * see manifest provider) and nothing heavy on the main process startup path.
 * Shizuku binder checks are done lazily/guarded at call sites instead.
 */
class AgentHubApp : Application() {
    override fun onCreate() {
        super.onCreate()
    }
}
