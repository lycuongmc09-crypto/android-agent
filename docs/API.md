# AgentHub API reference

Base URL: `http://127.0.0.1:8712` (loopback only, no auth — see README
"Security model"). All request and response bodies are JSON
(`application/json; charset=utf-8`; responses are always JSON). This document
describes the implementation exactly as written in
`server/ActionDispatcher.kt`, `server/HttpServer.kt`, and the frozen contract
in `core/Models.kt` / `core/Json.kt`. The server also exposes a live,
machine-readable version at `GET /tools` and `GET /openapi`.

* [Endpoints](#endpoints)
* [Common conventions](#common-conventions)
* [Endpoints in detail](#endpoints-in-detail)
* [Action enum](#action-enum) · [Batch semantics](#batch-semantics) · [Concurrency model](#concurrency-model) · [Limits](#limits) · [Python client](#python-client) · [v0.3 additions](#v03-additions)

## Endpoints

| Method | Path | Description |
|---|---|---|
| GET | `/health` | Liveness check |
| GET | `/status` | Merged device + Shizuku status |
| GET | `/tools` | Self-description: list of routes with params |
| GET | `/openapi` | Minimal OpenAPI 3.0 description |
| GET | `/dump` | Current accessibility window tree |
| POST | `/find` | Find UI nodes matching a query |
| POST | `/action` | Execute a single action |
| POST | `/batch` | Execute several actions sequentially |
| POST | `/shell` | Run a shell command |
| GET | `/history` | Recent request timeline (v0.2) |
| GET | `/screenshot` | PNG screenshot as base64 JSON (v0.2) |

Paths are normalized before routing: a missing leading `/` is added,
trailing `/` is stripped, and any `?query` suffix is ignored. An unknown
path is `404`; a known path with the wrong method is `405`.

## Common conventions

### Errors

Error bodies are always `{"ok":false,"error":"<message>"}`. Two families:

- **HTTP errors** — status is meaningful (400/404/405/409/413/500, see table
  below). Produced by routing, the HTTP layer, or request validation.
- **Action-level failures** — HTTP status is still `200`, but the body is an
  `ActionResult` with `"ok":false` and a `"message"` (e.g. the device
  returned `false` for a tap, or a shell command exited non-zero). Check
  `ok`, not just the status code, for `/action` and `/batch`.

| Status | Meaning | Where |
|---|---|---|
| 200 | Success (check `ok` for action-level failures) | all routes |
| 400 | Bad request: malformed/non-object JSON body, missing or unknown `action`, missing `actions` array, empty shell command, invalid `Content-Length`, malformed request line | dispatcher + HTTP layer |
| 401 | Token configured but `X-AgentHub-Token` header missing/wrong (v0.3, see [v0.3 additions](#v03-additions)) | dispatcher |
| 404 | Unknown path | dispatcher |
| 405 | Known path, wrong method (e.g. `POST /health`, `GET /action`) | dispatcher |
| 409 | Accessibility service not running (device-required routes/actions with no device) | `/dump`, `/find`, most `/action`s |
| 411 | `Transfer-Encoding: chunked` not supported | HTTP layer |
| 413 | Request body larger than 256 KiB (`Limits.MAX_BODY_BYTES`) | HTTP layer |
| 500 | Unhandled exception in a handler, or shell execution threw | HTTP layer / dispatcher |

### Field aliases

The parser is deliberately tolerant (hand-sent bodies from agents): numbers
may be JSON numbers or numeric strings, `action` names are case-insensitive
(`-`/spaces become `_`), both `{"query":{…}}` and flat fields work for
`/find`, and the JSON parser itself tolerates trailing commas, single-quoted
strings, and trailing junk (see `core/Json.kt`). Recognized aliases:

| Canonical | Aliases accepted |
|---|---|
| find: `text`, `textContains` | — (same names) |
| find: `contentDesc`, `contentDescContains` | `desc`, `descContains` |
| find: `resourceId`, `resourceIdContains` | `id`, `idContains` |
| find: `classNameContains` | `clsContains`, `cls` |
| find: `clickableOnly` | `clickable` |
| find: `maxResults` | `max` |
| action: `x`, `y` | `x1`, `y1` |
| action: `x2`, `y2` | `toX`, `toY` |
| action: `durationMs` | `duration` |
| action: `waitMs` | `wait` (falls back to `durationMs`) |
| action: `packageName` | `package`, `pkg` |
| action: `className` | `class`, `cls` |
| action: `globalAction` | `global`, `key`, `name` |
| action: `shellCommand` | `command`, `cmd` |
| action: `shellTimeoutMs` | `timeoutMs` |
| action: `repeats` | `repeat` |

Caveat: for `action:"key"` the dispatcher reads the **`key`** field (via the
`global` alias chain), *not* a `code` field — `{"action":"key","code":"ENTER"}`
sends an empty key. The Python client sends both `key` and `code` for safety.

## Endpoints in detail

### `GET /health`

```json
→ GET /health
← 200 {"ok":true,"service":"agenthub","version":"0.1.0","uptimeMs":12345,"port":8712}
```

`uptimeMs` is relative to server start; `port` is the configured/dispatcher
port. Use this as a readiness probe.

### `GET /status`

Merges the device's `DeviceStatus` with a live Shizuku probe (skipped
entirely when there is no Android `Context`, e.g. in tests):

```json
→ GET /status
← 200 {
  "ok": true,
  "accessibilityOn": true,
  "shizukuAvailable": true,
  "shizukuAuthorized": true,
  "shizukuUid": 2000,
  "screenWidth": 1080, "screenHeight": 2400, "density": 2.75,
  "foregroundPackage": "com.example", "foregroundClass": "MainActivity",
  "batteryPercent": 87, "isCharging": false, "sdkInt": 35,
  "serverPort": 8712, "uptimeMs": 12345
}
```

If the accessibility service is not bound, device fields fall back to zero/
empty values and `accessibilityOn` is `false` (it is forced `true` whenever a
device facade exists). This route never 409s.

### `GET /tools`

Self-description — read this first from a new agent:

```json
← 200 {"ok":true,"tools":[
  {"name":"health","method":"GET","path":"/health","description":"…","params":[]},
  {"name":"batch","method":"POST","path":"/batch","description":"Execute a list of actions sequentially…","params":["actions","stopOnError?"]}
]}
```

Each entry: `name`, `method`, `path`, `description`, `params` (strings;
trailing `?` means optional).

### `GET /openapi`

Minimal OpenAPI 3.0.0 document (`info.title=AgentHub`, `info.version=0.1.0`)
with one operation per path above, request-body property types for the POST
routes, and a single `200` response each. Enough for codegen-lite clients.

### `GET /dump`

```json
→ GET /dump            (or /dump?max=5  — also accepts ?limit=)
← 200 {"ok":true,"window":{
  "package":"com.example","class":"MainActivity","title":"Home",
  "bounds":{"left":0,"top":0,"right":1080,"bottom":2400,"width":1080,"height":2400,"cx":540,"cy":1200},
  "nodes":[ /* nested UiNode JSON, see below */ ]
}}
```

`409` (`accessibility service not running`) when no accessibility device is
bound. `max`/`limit` keeps only the first N top-level windows/nodes.

`UiNode` JSON (recursive; `children` omitted for leaves):

```json
{"bounds":{"left":0,"top":100,"right":500,"bottom":200,"width":500,"height":100,"cx":250,"cy":150},
 "text":"Sign in","desc":"Sign in button","id":"com.example:id/sign_in",
 "cls":"android.widget.Button","pkg":"com.example",
 "clickable":true,"longClickable":false,"scrollable":false,
 "editable":false,"visible":true,"enabled":true,
 "children":[ … ]}
```

Note the compact keys: `desc`, `id`, `cls`, `pkg`. `cx`/`cy` are the tap
points (bounds center, integer-truncated).

### `POST /find`

Body: a `FindQuery`, either flat or wrapped in `"query"`:

```json
→ POST /find
{"query":{"textContains":"Sign in","clickableOnly":true,"maxResults":20}}
← 200 {"ok":true,"count":1,"matches":[ /* UiNode JSON as in /dump */ ]}
```

Query semantics (`core/Models.kt: matchesQuery/findInTree`):

- `text` — equality with node text, **case-insensitive** unless `exact:true`
  (then case-sensitive). `textContains` is a case-insensitive substring test.
  Same rules for `contentDesc`/`contentDescContains`.
- `resourceId` — exact string equality (no case folding, no substring);
  `resourceIdContains` is a case-insensitive substring test.
- `classNameContains` — case-insensitive substring on the class name.
- `clickableOnly:true` — node is clickable **or any ancestor is clickable**
  (so a label inside a clickable button matches).
- All supplied criteria are AND-ed. Results are in pre-order (parents before
  children), capped at `maxResults` (clamped to 1..200).

`409` when accessibility is off. `400` on a non-object JSON body (an empty
body is treated as `{}` — i.e. "match everything", capped).

### `POST /action`

Body: one `RemoteCommand` (see [Action enum](#action-enum) and aliases
above). Response is an `ActionResult` (always HTTP 200 unless validation
fails with 400/409):

```json
→ POST /action
{"action":"tap","x":250,"y":150}
← 200 {"ok":true,"action":"TAP","message":"","durationMs":12}

→ POST /action
{"action":"shell","command":"id"}
← 200 {"ok":true,"action":"SHELL","message":"","durationMs":34,
      "data":{"stdout":"uid=2000(shell)…\n","stderr":"","exitCode":"0","timedOut":"false","via":"local"}}
```

`action` in the response is the canonical enum name. `durationMs` is
wall-clock execution time. `data` values are all strings. Action-specific
`taps`/`swipes` fields: `durationMs` (default 400, clamped 0..60000),
`repeats` (1..20, stops at the first failure).

Device-required actions with no accessibility device → `409` (the whole
request). `shell`, `wait`, and `status` work without a device.

### `POST /batch`

See [Batch semantics](#batch-semantics) below.

### `POST /shell`

Top-level (not wrapped in `ActionResult`):

```json
→ POST /shell
{"command":"getprop ro.build.version.release","timeoutMs":5000,"via":"auto"}
← 200 {"ok":true,"stdout":"15\n","stderr":"","exitCode":0,
       "timedOut":false,"via":"local","durationMs":21}
```

- `command` (alias `cmd`) is required and must be non-blank — otherwise
  `400 {"ok":false,"error":"empty command"}` and nothing executes.
- `timeoutMs` default 15000, clamped to 1..60000.
- `via`: `auto` (prefer Shizuku when bound, local otherwise), `local`,
  `shizuku`. The response `via` reports which identity actually ran it;
  `ok` is `exitCode == 0 && !timedOut`.
- `stdout`/`stderr` are each truncated to 32,000 chars.
- If the shell facade throws, the route returns `500`.

## Action enum

`RemoteAction` in `core/Models.kt` (canonical names; the API accepts the
lowercase forms, plus aliases `click`→`tap`, `type`→`type_text`,
`global_action`→`global`, `open_app`→`launch`):

| Action (wire) | Enum | Fields read | Executes on device as |
|---|---|---|---|
| `tap` | `TAP` | `x`, `y` | `tap(x, y)` |
| `long_press` | `LONG_PRESS` | `x`, `y`, `durationMs` | `longPress(x, y, durationMs)` |
| `double_tap` | `DOUBLE_TAP` | `x`, `y` | `doubleTap(x, y)` |
| `swipe` | `SWIPE` | `x`, `y`, `x2`, `y2`, `durationMs` | `swipe(…)` |
| `type_text` (alias `type`) | `TYPE_TEXT` | `text` | `typeText(text)` |
| `set_text` | `SET_TEXT` | `text` | `setTextOnFocused(text)` |
| `key` | `KEY` | `key` (or `global`/`name`/`text`) | `key(code)` |
| `global` | `GLOBAL` | `global` (or `key`/`name`/`text`) | `globalAction(name)` |
| `launch` (alias `open_app`), `package` | `LAUNCH`, `PACKAGE` | `package` | `launch(package)` |
| `wait` | `WAIT` | `waitMs` (or `durationMs`), clamped 0..10000 | sleeps; no device needed |
| `shell` | `SHELL` | `command`, `timeoutMs`, `via` | `ShellFacade.exec(…)`; no device needed |
| `find` | `FIND` | find-query fields | `find(query)`; result `data.count` only (use `POST /find` for nodes) |
| `dump` | `DUMP` | — | `dumpTree()`; result `data` has `package`/`class`/`nodes` counts only (use `GET /dump` for the tree) |
| `status` | `STATUS` | — | `data` has `accessibilityOn`, `foregroundPackage/Class`; no device needed |
| `click_text`, `click_desc`, `scroll_node`, `screenshot_path`, `batch_open`, `batch_close` | same names | — | **Defined but not executed**: return `200 {"ok":false,"message":"unsupported action: …"}` |

All actions accept `repeats` (1..20): the action runs that many times,
stopping at the first failure; `durationMs` covers all repeats.

Unknown action name → `400 {"ok":false,"error":"unknown action: <raw>"}`;
missing `action` → `400 … "missing action"`.

## Batch semantics

```json
→ POST /batch
{"actions":[
   {"action":"launch","package":"com.example"},
   {"action":"wait","waitMs":500},
   {"action":"tap","x":540,"y":1200},
   {"action":"type_text","text":"hello"}
 ],
 "stopOnError": false}
← 200 {"ok":true,"results":[
   {"ok":true,"action":"LAUNCH","message":"","durationMs":40},
   {"ok":true,"action":"WAIT","message":"","durationMs":500},
   {"ok":true,"action":"TAP","message":"","durationMs":12},
   {"ok":true,"action":"TYPE_TEXT","message":"","durationMs":9}
 ]}
```

- Sequential, in order, on the calling thread — screen state is shared, so
  items never run in parallel inside a batch.
- `ok` is the AND of all item results (an empty `actions` array yields
  `{"ok":true,"results":[]}`).
- `stopOnError:true` halts after the first failed item (the failed item is
  included in `results`; later items are skipped). Default `false`: run all.
- At most the first 50 items (`Limits.MAX_BATCH_ACTIONS`) are executed;
  extra items are silently dropped.
- A malformed item doesn't fail the request: it contributes
  `{"ok":false,"action":"unknown","message":"…"}` (or the raw action name)
  to `results` — and counts for `stopOnError`.
- A missing/non-array `actions` field → `400 "missing actions array"`.
- Unlike single `/action`, batch items do **not** 409 when accessibility is
  off: device actions come back as per-item `ok:false` results ("accessibility
  service not running").

## Concurrency model

- The socket layer (`HttpServer`) accepts connections on one accept thread
  and handles each connection on a cached thread pool; a connection is
  served with HTTP/1.1 keep-alive until the client closes it.
- `ActionDispatcher.handle(...)` is stateless routing/parsing ("pure glue"):
  concurrent requests dispatch truly in parallel **across** requests —
  e.g. a `/shell` and an `/action` in flight at once run concurrently.
- **Within** the device, gestures are serialized: the accessibility service
  takes one lock around gesture dispatch, so taps/swipes never overlap even
  from parallel requests. Tree reads (`/dump`, `/find`) go through the
  accessibility service's own thread model.
- `/batch` is one request executed sequentially (see above); concurrency
  comes from issuing separate requests, not from batching.
- Practical guidance: agents should generally serialize their own
  UI-driving requests (screen state is inherently sequential), and use
  separate requests only for independent work such as a long shell command
  alongside polling `/health`.

## Limits

From `core/Models.kt` (`Limits`), enforced by the HTTP layer/dispatcher:

| Limit | Value | Effect |
|---|---|---|
| `PORT_DEFAULT` | 8712 | default listen port (loopback) |
| `MAX_BODY_BYTES` | 256 KiB | larger → `413` |
| `MAX_BATCH_ACTIONS` | 50 | extra batch items dropped |
| `MAX_SHELL_TIMEOUT_MS` | 60 000 | `timeoutMs` clamped to ≤ this |
| `MAX_OUTPUT_CHARS` | 32 000 | per-stream truncation of shell output |
| `MAX_FIND_RESULTS` | 200 | `maxResults` clamped to ≤ this |
| `MAX_SCREENSHOT_BYTES` | 8 MiB | defined for future screenshot support |

Plus per-action clamps: `durationMs` 0..60000, `waitMs` 0..10000,
`repeats` 1..20, shell timeout ≥ 1 ms.

## Python client

`tools/agenthub.py` (stdlib only, Python 3.8+):

```python
from agenthub import AgentHub
hub = AgentHub()  # http://127.0.0.1:8712
hub.health(); hub.status(); hub.tools(); hub.dump()
hub.find(textContains="Sign in", clickableOnly=True)
hub.tap(540, 1200); hub.swipe(540, 1800, 540, 600, duration_ms=300)
hub.type_text("hello"); hub.key("ENTER"); hub.launch("com.example"); hub.wait(500)
hub.shell("id")                       # {"command": ..., "timeoutMs": ..., "via": ...}
hub.action("tap", x=1, y=2)           # raw escape hatch
hub.batch([{"action": "wait", "waitMs": 100}, {"action": "tap", "x": 1, "y": 2}])
```

CLI: `python tools/agenthub.py [--base URL] <command> …` with commands
`health|status|tools|dump|find|action|batch|shell|tap|swipe|type|key|launch|wait`;
prints the JSON response, exits `1` on `ok:false` or HTTP errors.

## v0.2 additions

> **Status:** this section is the v0.2 contract. The Python client in
> `tools/agenthub.py` already sends exactly these fields (and the CLI exposes
> matching subcommands). Where a server was still v0.1 at the time of writing,
> the note says so explicitly — clients must check the **version string in
> `GET /health` / `GET /openapi`** (`info.version`) rather than trusting this
> document alone. v0.1 servers answer `404` for `/history` and `/screenshot`,
> and `200 {"ok":false,"message":"unsupported action: …"}` for the new actions
> below (the old stub behaviour); `GET /health` on v0.1 has no stats fields.

### Timeline / history — `GET /history`

```json
→ GET /history
← 200 {"ok":true,"entries":[
  {"seq":42,"ts":1730000000000,"method":"POST","path":"/action",
   "action":"TAP","status":200,"ok":true,"durationMs":12,"error":null}
]}
```

- One entry per handled request (newest last), capped server-side (ring
  buffer; see Limits). `seq` is monotonic across the server lifetime;
  `ts` is epoch ms; `error` is `null` on success.
- Unknown/`404`-style paths are not recorded (verify against your server's
  `/tools`); matching is on the **normalized** path (no query string).

### `/health` extra stats fields

v0.2 `GET /health` adds counters (additive — old fields unchanged):

```json
← 200 {"ok":true,"service":"agenthub","version":"0.2.0","uptimeMs":12345,
        "port":8712,"requests":128,"errors":3,"avgMs":9.4}
```

| Field | Type | Meaning |
|---|---|---|
| `requests` | int | Total handled requests since start (all routes incl. `/health` itself — read *after* the reply or subtract 1) |
| `errors` | int | Requests answered with HTTP status ≥ 400 (action-level `ok:false` on HTTP 200 does **not** count) |
| `avgMs` | number | Mean handler duration in ms across `requests` (0 before the first request) |

v0.1 servers omit all three — treat absence as v0.1.

### New actions (`POST /action`, also usable inside `/batch`)

All return the standard `ActionResult` on HTTP 200; device-required ones 409
when Accessibility is off.

| Wire action | Enum | Fields sent by client | Semantics |
|---|---|---|---|
| `click_text` | `CLICK_TEXT` | `text` | Find first node whose text **equals** `text` (case-insensitive, `clickableOnly` semantics: a clickable ancestor's center is tapped), tap its `cx,cy`. `{"action":"click_text","text":"Sign in"}`. No match → `ok:false` `message:"not found: …"`, `data.count="0"`. |
| `click_desc` | `CLICK_DESC` | `contentDesc` | Same, matching `contentDesc` equality. `{"action":"click_desc","contentDesc":"Sign in button"}`. |
| `click_id` | `CLICK_ID` | `resourceId` | Same, matching `resourceId` **exact** equality. `{"action":"click_id","resourceId":"com.example:id/sign_in"}`. Note: v0.1 `RemoteAction` has no `CLICK_ID` member — a v0.2 server must add it (and map `resourceId`/`id`); on v0.1 this is `400 unknown action`. |
| `scroll_node` | `SCROLL_NODE` | `x,y` (center of target) or find fields* | Scroll the scrollable node at/near the point (or first scrollable node matching the supplied find fields) by one page. *v0.2 field set: `{"action":"scroll_node","x":540,"y":1200}` suffices; `direction:"up"\|"down"` optional, default `down`. |
| `scroll_to_text` | `SCROLL_TO_TEXT` | `text`, `maxSwipes` (default 8) | Repeatedly swipe-up the first scrollable container (re-find after each swipe) until a node with text exactly `text` (case-insensitive) becomes visible or `maxSwipes` is exhausted; then tap it if clickable. `data.swipes` = swipes used. No scrollable / not found → `ok:false` with `data.swipes`. |
| `wait_until` | `WAIT_UNTIL` | `text`?, `packageName`?, `timeoutMs` (default 5000) | Poll `/find`-equivalent every ~100 ms until (`text` node exists) AND/OR (`foregroundPackage == packageName`); at least one condition required. Success → `ok:true`, `data.waitedMs`; timeout → `ok:false`, `message:"timeout waiting for …"`. Client sends only fields that are set. |
| `pinch` | `PINCH` | `x`, `y`, `scale` | Two-pointer pinch centred at `(x,y)`; `scale>1` zooms in, `<1` zooms out (clamped server-side to 0.25..4). Implemented as one dispatched multi-touch gesture (both pointers move symmetrically). |
| `drag` | `DRAG` | `x`,`y`,`x2`,`y2`, `durationMs`? | Like `swipe` but the accessibility gesture holds the start point briefly and uses a path with eased acceleration (drag-and-drop friendly). Client sends canonical `x/y/x2/y2` (not `x1/toX`). |
| `screenshot` | `SCREENSHOT` | — (see `GET /screenshot` for the image) | Action form: returns `ok:true` + `data:{width,height,format}` metadata only (no bytes in `ActionResult.data`, which is string-valued). Use `GET /screenshot` for pixels. |

Python client: `hub.click_text("Sign in")`, `hub.click_id("com.example:id/btn")`,
`hub.click_desc("OK")`, `hub.scroll_to_text("Settings", max_swipes=8)`,
`hub.wait_until(text="Home", package="com.example", timeout_ms=5000)`,
`hub.pinch(540, 1200, 2.0)`, `hub.drag(100, 100, 100, 800, duration_ms=600)`,
`hub.screenshot()` (dict), `hub.history()`.

CLI: `click-text`, `click-id`, `scroll-to-text`, `wait-until`, `history`,
`screenshot` (prints **truncated** JSON — long base64 values are elided),
`pinch`, `drag`.

### Relative coordinates

Tap/swipe/drag/pinch coordinates may be given relative to the screen size:

- `{"action":"tap","x":0.5,"y":0.25,"rel":true}` — `x`/`y` are fractions of
  screen width/height (0..1), resolved server-side against the current
  `screenWidth`/`screenHeight` from `/status`.
- …or explicitly: `{"action":"tap","xRel":0.5,"yRel":0.75}` — `rel` implied;
  `xRel`/`yRel` are the fractions and `x`/`y` are ignored for that axis.
- Applies to `tap`, `long_press`, `double_tap`, `swipe`, `drag`, `pinch`
  (both endpoints). Absolute integer pixels remain the default and are
  unchanged. Fractions outside 0..1 are clamped server-side.

### `GET /screenshot`

```json
→ GET /screenshot
← 200 {"ok":true,"format":"png","width":1080,"height":2400,
        "bytes":123456,"base64":"iVBORw0KGgo…"}
```

- `base64` is standard-alphabet Base64 of the PNG bytes (no data-URI prefix);
  `bytes` is the decoded size. Payloads are capped at
  `Limits.MAX_SCREENSHOT_BYTES` (8 MiB).
- **409** `{"ok":false,"error":"screenshot unavailable"}` when capture is not
  possible (no Accessibility service bound, API < 30 `takeScreenshot` test,
  or a `FLAG_SECURE` window) — never an empty-string `base64` with `ok:true`.
- v0.1 servers: `404 not found: GET /screenshot` (path does not exist yet).

### `batch_open` / `batch_close` — current behaviour (stub)

v0.2 keeps these as **stubs**: both actions are recognized (`RemoteAction`
members) but not executed. Concretely, on `POST /action`
(`{"action":"batch_open"}`) the server returns HTTP 200:

```json
← 200 {"ok":false,"action":"BATCH_OPEN","message":"unsupported action: BATCH_OPEN","durationMs":0}
```

(`BATCH_CLOSE` analogously.) They do **not** open a transactional batch, buffer
actions, or change state; no request can wait "inside" an open batch. Use
`POST /batch` for multi-action flows today. A future v0.3 may give
`batch_open`/`batch_close` real session semantics (see `docs/BRAINSTORM.md`).

## v0.3 additions

> **Status:** v0.3 contract. Supersedes the v0.2 notes above where they
> conflict (notably the `batch_open`/`batch_close` stub and `/history`
> entry shape). Additive otherwise: v0.2 requests keep working.

### Authentication — `X-AgentHub-Token` header

When a shared-secret token is configured on the server (non-blank), every
request must carry it in the `X-AgentHub-Token` header
(`Limits.AUTH_HEADER` = `x-agenthub-token`; header names are matched
case-insensitively, and `?token=` is accepted as a fallback):

```http
GET /health
X-AgentHub-Token: <secret>
```

- Missing or wrong token → `401 {"ok":false,"error":"unauthorized","errorKind":"bad_request"}`.
  Comparison is constant-time (`tokenEquals` in `core/Models.kt`).
- No token configured → no auth, exactly as before (loopback trust model).
- Python client: `AgentHub(token="...")`, CLI `--token TOKEN`, or env
  `AGENTHUB_TOKEN` (constructor/CLI both honour it); the header is sent
  only when a token is set.

### `errorKind` — machine-readable failure class

`ActionResult.errorKind` (`core/Models.kt`) is emitted in JSON only on
failure (`""`/absent on success). HTTP error bodies may carry it too
(e.g. the 401 above and the screenshot 409 below).

| `errorKind` | Meaning |
|---|---|
| `not_found` | `click_*`/`find` target absent in the current tree |
| `no_accessibility` | Accessibility device absent/not bound (route-level `409` family) |
| `bad_request` | Request failed validation (incl. missing coordinates, unauthorized) |
| `timeout` | `wait_until` deadline exceeded |
| `unsupported` | Action/capability not available on this build (incl. `batch_open`, screenshot 409) |
| `shell_error` | Shell execution threw or failed at the transport level |
| `device_false` | Device facade returned `false` (e.g. a tap that did not dispatch) |
| `internal` | Unhandled exception in a handler (`500` family) |

### Coordinate validation (400) and absolute-default guidance

- `tap`/`long_press`/`double_tap` require `x` **and** `y`; `swipe`/`drag`
  require `x`, `y`, `x2`, `y2`; `pinch` requires `x`, `y`. Missing
  coordinates → `400`, and nothing is executed (no silent tap at 0,0).
- **Coordinates are absolute pixels by default.** Relative mode is opt-in
  per request only: `rel:true` (all axes) or a per-axis `xRel`/`yRel`/
  `x2Rel`/`y2Rel`. A **numeric** `xRel`/`yRel` *is* the fraction (0..1,
  clamped): `{"action":"tap","xRel":0.5,"yRel":0.25}` on a 1000×2000
  screen taps (500, 500) — no `x`/`y` needed in that form.
- Guidance: prefer absolute `cx`/`cy` from a fresh `/dump` or `/find`
  immediately before acting (screens/scroll positions change); use
  relative fractions for portable scripts across devices/rotations.

### `/history` fields (v0.3 shape) and the health/history filter

```json
→ GET /history
← 200 {"ok":true,"count":1,"history":[
  {"seq":7,"method":"POST","path":"/action","ok":true,"status":200,
   "timestampMs":1730000000000,"durationMs":12,
   "action":"TAP","actionOk":true,"error":""}]}
```

- Fields: `seq` (monotonic per server lifetime, from 1), `method`, `path`,
  `ok` (HTTP status < 400), `status`, `timestampMs`, `durationMs`,
  `action` (canonical action name; `"-"` for non-action routes),
  `actionOk` (the `ActionResult.ok` for `/action`/`/batch`/`/shell`;
  HTTP-level ok otherwise), `error` (`""` on success, else the
  message/error text, truncated to 200 chars). Latest first, ring-capped
  at 100 entries.
- **Filter:** `GET /health` and `GET /history` are *not* recorded —
  poll them freely; they never grow `count` or appear as entries.

### `GET /screenshot` — `data` field and 409 shape

```json
← 200 {"ok":true,"action":"SCREENSHOT","encoding":"base64","mime":"image/png",
       "bytes":123456,"data":"iVBORw0KGgo…"}
← 409 {"ok":false,"error":"screenshot via accessibility requires API30+ / not available",
       "errorKind":"unsupported","action":"SCREENSHOT"}
```

The base64 PNG is the top-level **`data`** field (the Python client's
`screenshot()` returns this dict; the CLI prints it truncated). On `409`
there is **no** `data` field at all.

### `/batch` — dropped count is reported

At most the first 50 items (`Limits.MAX_BATCH_ACTIONS`) execute. Extras
are no longer silent: the response reports how many were dropped, e.g.
51 items → `"results":[…50 items…],"dropped":"1"`.

### `batch_open`/`batch_close` — now honestly unsupported

v0.3 supersedes the v0.2 `ok:true` stub: `POST /action
{"action":"batch_open"}` (and `batch_close`) returns HTTP 200 with
`{"ok":false,"action":"BATCH_OPEN","errorKind":"unsupported",…}`. There
are still no open/close batch sessions — use `POST /batch`.

### `wait_until` repeats guard

Extended actions (`wait_until`, `click_*`, `scroll_to_text`, `pinch`,
`drag`, `screenshot`) run **once** per request regardless of `repeats`:
they loop/poll internally, so `repeats` is not multiplied on top.

### Launch on Android 11+ — manifest `<queries>`

Since API 30, package visibility hides other apps unless declared. The
app manifest declares `<queries>` for `MAIN`/`LAUNCHER` intents, so
launcher resolution behind `launch`/`open_app` works on modern Android;
targets that are not launcher-queryable can still fail to launch.
