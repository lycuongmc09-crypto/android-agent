# AgentHub

AgentHub turns an Android phone into a fast, scriptable control target for AI
agents and developers: a tiny on-device HTTP server (loopback only) that can
dump the accessibility UI tree, find widgets, tap/swipe/type, press keys,
launch apps, and run shell commands — all over plain JSON at
`http://127.0.0.1:8712`.

No AndroidX, no Compose, no networking libraries. Framework APIs + Kotlin
stdlib only; JSON is a small hand-written writer/parser
(`dev.agenthub.core.Json`). Min SDK 26 (Android 8.0), compile/target SDK 35.

## Why

AI agents that drive Android UIs usually pay for every screenshot or
`uiautomator dump` round-trip and guess coordinates from pixels. AgentHub
gives the agent the structured accessibility tree plus direct actions on the
same request/response channel:

- **Find by structure, not pixels** — query by text/content-desc/resource-id/
  class with exact, contains, and clickable-ancestor matching, and get back
  node bounds (including `cx`/`cy` centers) in one call.
- **Local and fast** — the server runs on the phone itself; requests never
  leave loopback. A tap is one short HTTP round-trip.
- **One API for everything** — gestures, text input, global actions, app
  launch, and shell in a single `/action` vocabulary, plus sequential
  `/batch` for multi-step flows without N round-trips of bookkeeping.
- **Shell when you need it** — run commands in the app sandbox, optionally
  elevated via Shizuku (uid 2000 `shell`, or root if Shizuku runs as root).

## Architecture

```
┌────────────────────────────── host / agent ──────────────────────────────┐
│  AI agent · curl · tools/agenthub.py (stdlib Python) · CI scripts        │
└───────────────┬──────────────────────────────────────────────────────────┘
                │ HTTP/1.1 over 127.0.0.1:8712
                │   (adb forward tcp:8712 tcp:8712, or same-device curl)
┌───────────────▼─────────────────────── phone ────────────────────────────┐
│  AgentHubService (foreground service)                                    │
│    └─ HttpServer  (java.net.ServerSocket, binds 127.0.0.1 only,          │
│                    cached thread pool, keep-alive)                       │
│         └─ ActionDispatcher.handle(method, path, query, body)            │
│              routing · JSON parse (core.Json) · limits · result JSON     │
│              ├─ DeviceFacade ── AgentAccessibilityService                │
│              │     dump/find tree, gestures (serialized on one lock),    │
│              │     text input, keys, global actions, launch              │
│              └─ ShellFacade ─── ShizukuShell ── IShellService (AIDL)     │
│                               └─ LocalShell (app-sandbox fallback)       │
│  MainActivity: start/stop server, open Accessibility settings,           │
│                request Shizuku authorization                             │
└──────────────────────────────────────────────────────────────────────────┘
```

| Piece | File |
|---|---|
| Frozen contract types + tree queries | `app/src/main/java/dev/agenthub/core/Models.kt` |
| JSON writer + tolerant parser | `app/src/main/java/dev/agenthub/core/Json.kt` |
| Accessibility device (gestures, tree) | `core/AgentAccessibilityService.kt` |
| Shell: local + Shizuku | `core/LocalShell.kt`, `core/ShizukuShell.kt`, `shizuku/ShellUserService.kt`, `aidl/.../IShellService.aidl` |
| Loopback HTTP server | `server/HttpServer.kt` |
| Routing / actions / batch | `server/ActionDispatcher.kt` |
| Foreground service + app + UI | `server/AgentHubService.kt`, `AgentHubApp.kt`, `ui/MainActivity.kt` |
| Python client | `tools/agenthub.py` |

Full endpoint reference: [docs/API.md](docs/API.md). The server also describes
itself live at `GET /tools` and `GET /openapi` — agents should read `/tools`
first.

## Quickstart

### 1. Get the APK

- **From CI (no local SDK needed):** push/open a PR or run the
  *Build & Release* workflow on GitHub Actions; download the
  `agenthub-debug-apk` artifact (also published on `v*` tags as a release).
- **Locally** (JDK 17, Android SDK platform 35 + build-tools 35.0.0,
  Gradle 8.9): `gradle :app:assembleDebug` →
  `app/build/outputs/apk/debug/app-debug.apk`.

### 2. Install and turn on Accessibility

```bash
adb install -r app-debug.apk
```

Open **AgentHub** in the launcher, tap *Start server*, then enable the
service in system settings: **Settings → Accessibility → AgentHub → On**.
Without Accessibility the server still runs (and `/shell` still works), but
UI actions answer `409` / `ok:false` because there is no device to drive.

### 3. (Optional) Shizuku for elevated shell

Install and start [Shizuku](https://github.com/RikkaApps/Shizuku), then in
AgentHub tap the Shizuku authorize button and approve. `/shell` with
`"via":"shizuku"` then runs as uid 2000 (or root); `"via":"auto"` (default)
prefers Shizuku when bound and falls back to the app-sandbox shell. AgentHub
works fine without Shizuku — shell is just less privileged.

### 4. Reach the server

From the host (over USB):

```bash
adb forward tcp:8712 tcp:8712
curl -s http://127.0.0.1:8712/health
```

Or from the phone itself (e.g. Termux), no forward needed:

```bash
curl -s http://127.0.0.1:8712/health
# {"ok":true,"service":"agenthub","version":"0.1.0","uptimeMs":1234,"port":8712}
```

### 5. Drive it

```bash
# What can I do?
curl -s http://127.0.0.1:8712/tools

# See the current screen as a UI tree
curl -s http://127.0.0.1:8712/dump

# Find something tappable (returns bounds incl. cx/cy)
curl -s -X POST http://127.0.0.1:8712/find -H 'Content-Type: application/json' \
  -d '{"query":{"textContains":"Sign in","clickableOnly":true}}'

# Tap, swipe, type
curl -s -X POST http://127.0.0.1:8712/action -H 'Content-Type: application/json' \
  -d '{"action":"tap","x":540,"y":1200}'
curl -s -X POST http://127.0.0.1:8712/action -H 'Content-Type: application/json' \
  -d '{"action":"swipe","x":540,"y":1800,"x2":540,"y2":600,"durationMs":300}'
curl -s -X POST http://127.0.0.1:8712/action -H 'Content-Type: application/json' \
  -d '{"action":"type_text","text":"hello"}'

# Shell
curl -s -X POST http://127.0.0.1:8712/shell -H 'Content-Type: application/json' \
  -d '{"command":"getprop ro.build.version.release"}'

# Several actions, one request, run in order
curl -s -X POST http://127.0.0.1:8712/batch -H 'Content-Type: application/json' \
  -d '{"actions":[{"action":"wait","waitMs":300},{"action":"tap","x":540,"y":1200}]}'
```

Or skip curl — the stdlib-only Python client wraps all of the above:

```bash
python tools/agenthub.py health
python tools/agenthub.py shell "id"
python tools/agenthub.py tap 540 1200
python tools/agenthub.py find --text-contains "Sign in" --clickable-only
python tools/agenthub.py batch --json '{"actions":[{"action":"wait","waitMs":100}]}'
```

```python
from agenthub import AgentHub  # tools/agenthub.py
hub = AgentHub()                       # http://127.0.0.1:8712
hub.tap(540, 1200)
hits = hub.find(textContains="Sign in", clickableOnly=True)
print(hub.shell("getprop ro.product.model")["stdout"])
```

## What's new in v0.2

- **Find-and-tap in one call:** `click_text`, `click_desc`, `click_id`, plus auto-scrolling `scroll_to_text` and server-side `wait_until` polling — no more agent-side find→tap coordinate plumbing.
- **Richer gestures:** `pinch` (zoom) and `drag` (hold-then-move) alongside `tap`/`swipe`.
- **Relative coordinates:** `rel:true` with `x`/`y` as 0..1 fractions, or explicit `xRel`/`yRel` — scripts survive rotation/screen-size changes.
- **Observability:** `GET /history` request timeline, `GET /health` gains `requests`/`errors`/`avgMs` counters, and `GET /screenshot` returns PNG-as-base64 JSON (`409` when unavailable).
- **Python client + CLI** gain matching helpers/subcommands (`click-text`, `click-id`, `scroll-to-text`, `wait-until`, `history`, `screenshot`, `pinch`, `drag`); `batch_open`/`batch_close` remain documented stubs — use `/batch`.
- Details: [docs/API.md](docs/API.md#v02-additions). Roadmap ideas: [docs/BRAINSTORM.md](docs/BRAINSTORM.md).

## What's new in v0.3

- **Optional shared-secret auth:** with a token configured, every request needs the `X-AgentHub-Token` header (missing/wrong → `401`); no token = unchanged loopback behaviour. Python: `AgentHub(token=...)`, CLI `--token`, or env `AGENTHUB_TOKEN`.
- **Machine-readable failures:** `ActionResult.errorKind` (`not_found|no_accessibility|bad_request|timeout|unsupported|shell_error|device_false|internal`, absent on success); `/history` entries gain `seq`/`action`/`actionOk`/`error` (`/health` + `/history` themselves are not recorded).
- **Stricter coords & batch:** tap/swipe/etc. without required coordinates → `400` (coordinates are absolute pixels by default; numeric `xRel`/`yRel` are fractions); `/batch` reports dropped items past 50 (`"dropped":"1"`); `batch_open`/`batch_close` are now honestly `unsupported`; `GET /screenshot` carries the PNG in its top-level `data` field (`409` + `errorKind:"unsupported"` when unavailable).
- Details: [docs/API.md](docs/API.md#v03-additions).

## API summary

| Method & path | Purpose |
|---|---|
| `GET /health` | Liveness, version, uptime, port |
| `GET /status` | Accessibility/Shizuku state, screen, foreground app, battery, SDK |
| `GET /tools` | Machine-readable list of routes (read this first) |
| `GET /openapi` | Minimal OpenAPI 3.0 description of every path |
| `GET /dump?max=N` | Current window as nested UI nodes |
| `POST /find` | Search the window tree (`text`, `textContains`, `desc`, `id`, `idContains`, `clsContains`, `clickableOnly`, `maxResults`, `exact`) |
| `POST /action` | One action: `tap`, `long_press`, `double_tap`, `swipe`, `type_text`, `set_text`, `key`, `global`, `launch`, `wait`, `shell`, `find`, `dump`, `status`, … |
| `POST /batch` | `{"actions":[…], "stopOnError":bool}` — sequential execution, per-action results |
| `POST /shell` | `{"command":…, "timeoutMs":…, "via":"auto\|local\|shizuku"}` |

Details, field aliases, error codes, action table, limits and concurrency:
[docs/API.md](docs/API.md).

## Security model

- **Loopback only.** The server binds `127.0.0.1` exclusively — never
  `0.0.0.0`. Nothing is reachable from the LAN/Wi-Fi.
- **No authentication by default — by design, and it matters.** Any process
  that can reach `127.0.0.1:8712` on the phone (any installed app, or your
  host machine once you `adb forward`) can drive the UI and run shell
  commands, at the app-sandbox uid, or elevated if you granted Shizuku.
  Treat the phone/host as trusted while the server runs; stop it when done.
  You can configure a shared-secret token (v0.3): requests without a
  correct `X-AgentHub-Token` header then get `401` (the Python client
  sends it via `token=`/`--token`/`AGENTHUB_TOKEN`).
- `adb forward tcp:8712 tcp:8712` exposes the port on the **host's**
  loopback only. Do not forward it further (no LAN exposure, no
  `adb reverse` tricks onto untrusted networks).
- Hard caps from `Limits` (`core/Models.kt`): 256 KiB request bodies, 50
  actions per batch, 60 s shell timeout, 32k chars of shell output, 200 find
  results. The app sets `allowBackup="false"`.

## Build & test

CI is the source of truth (`.github/workflows/build.yml`, ubuntu-latest,
JDK 17, Gradle 8.9): `:app:testDebugUnitTest` then `:app:assembleDebug`;
tagged releases publish the APK. Unit tests are pure JVM (JUnit 4) — JSON,
tree matching, and the dispatcher against fake `DeviceFacade`/`ShellFacade`
implementations — so they run without a device or Android runtime:

```
app/src/test/java/dev/agenthub/core/JsonTest.kt
app/src/test/java/dev/agenthub/core/ModelsTest.kt
app/src/test/java/dev/agenthub/server/DispatcherParseTest.kt
```

The Python client has no dependencies beyond the standard library:
`python tools/agenthub.py …` (Python 3.8+).

## Limitations

- **Accessibility-dependent.** No Accessibility service ⇒ no UI tree and no
  gestures (`409`). Some apps (games, `FLAG_SECURE` screens) expose little or
  no tree; coordinates from a stale `/dump` can miss after the UI changes —
  re-find right before acting.
- **No screenshot endpoint in v0.** There is a `screenshot_path` action enum
  value, but the dispatcher does not implement it yet (returns `ok:false`).
  Same for `click_text`, `click_desc`, `scroll_node`, and `batch_open`/
  `batch_close` — defined in `RemoteAction`, not yet executed.
- **Gestures are serialized** on a single lock in the accessibility service,
  and one `/batch` runs strictly in order — safe, but not parallel. Separate
  requests run on separate server threads and can interleave.
- **Shell output is truncated** to 32,000 characters per stream, and commands
  are single strings (`/bin/sh -c`-style via the shell facades), not argv.
- **No auth/TLS** (see Security). This is a developer/agent tool, not a
  remote-admin product.
- Android 8.0+ only (minSdk 26); Shizuku features need the Shizuku app/server
  running separately.
