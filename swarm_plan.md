# Plan: AgentHub — Android control hub for AI agents (Build)
Repo map: new standalone repo (public). Kotlin, no AndroidX, framework-only. Android 8+ (API 26), compile/target 35. CI: ubuntu-latest, JDK 17, AGP 8.7.3, Kotlin 2.0.21, Gradle 8.9.
Contract: app/src/main/java/dev/agenthub/core/Models.kt + Json.kt (frozen v0), IShellService.aidl.
Check: gradle :app:testDebugUnitTest :app:assembleDebug (CI). Local syntax only.
## Tasks
- T1 | owner: sub | files: core/AgentAccessibilityService.kt | depends: - | accept: kotlinc-style compile via CI | status: todo
- T2 | owner: sub | files: core/LocalShell.kt, core/ShizukuShell.kt, shizuku/ShellUserService.kt | depends: - | accept: CI | status: todo
- T3 | owner: sub | files: server/HttpServer.kt | depends: - | accept: CI | status: todo
- T4 | owner: sub | files: server/ActionDispatcher.kt | depends: - | accept: CI | status: todo
- T5 | owner: sub | files: server/AgentHubService.kt, AgentHubApp.kt, ui/MainActivity.kt | depends: - | accept: CI | status: todo
- T6 | owner: sub | files: app/src/test/**, README.md, docs/API.md, tools/agenthub.py | depends: - | accept: CI unit tests | status: todo
Critical path: T1+T2+T3+T4 -> T5 -> CI green
Rules: no AndroidX/Compose/new deps; no commits/pushes; server binds 127.0.0.1 only; JSON only via dev.agenthub.core.Json; gestures serialized through one Mutex in service.
