# AgentHub brainstorm — 100 ideas

Concrete API/behaviour proposals for AgentHub, grouped by area. `[v0.2]` =
implemented (or contracted) in v0.2; `[NEXT]` = top-5 next (see "Top 5 next"
after the list). Rationale is one line each. Companion: `docs/API.md`.

## Gesture (1–12)

1. `pinch(x,y,scale)` two-pointer gesture, `scale` in 0.25..4 — zoom maps/photos in one call. [v0.2]
2. `drag(x1,y1,x2,y2,durationMs)` eased hold-then-move path — drag-and-drop, reorder lists, slider scrubbing. [v0.2]
3. `swipe` with `path:"arc"`/`"curve"` — natural curved flings instead of straight lines (some apps reject straight-line automation).
4. `tap_rel`/`rel:true` + `xRel`/`yRel` fractional coords — scripts survive rotation/resolution changes. [v0.2]
5. `multi_tap(n, intervalMs)` — one call for double/triple taps with real timing, not N round-trips.
6. `long_press` with `durationMs` tolerance + early-lift on `ok:false` — avoids context-menu overshoot.
7. Recorded gesture replay: `POST /gesture {points:[{x,y,t}],durationMs}` — replay human traces for flaky drags.
8. `pinch` with explicit `x2,y2` second finger endpoint — asymmetric pinches (rotate-style zooms in editors).
9. `swipe` velocity profiles (`fast|slow|flick`) — fling vs. scroll-by-page shouldn't share one duration knob.
10. Pressure/velocity metadata on gesture dispatch (`dispatchGesture` path points) — future-proof against anti-bot heuristics.
11. `tap` with `waitForIdle:true` — server polls `rootInActiveWindow` idle before returning, killing tap→dump races.
12. Gesture cancellation: `{"action":"cancel_gesture"}` — stop a runaway swipe/fling immediately.

## Find / Dump (13–24)

13. `click_text`/`click_desc`/`click_id` one-shot find+tapp (exact, clickable-ancestor aware). [v0.2]
14. `scroll_to_text(text,maxSwipes=8)` auto-scroll-until-found — long lists stop needing agent-side loops. [v0.2]
15. `scroll_node(x,y,direction)` scrolls the scrollable ancestor at a point — precise vs. global first-scrollable guess. [v0.2]
16. `wait_until(text?,package?,timeoutMs)` server-side poll (~100 ms) — one request instead of client poll loops. [v0.2]
17. `wait_idle(timeoutMs)` — returns when window tree stops changing (debounced dump hash).
18. `/dump?flat=true` — flattened node list with depth paths (`0/2/1`) for easier agent parsing.
19. `/find` returning `matchedAncestor` — report which clickable ancestor will actually receive the tap. [v0.3-partial: `click_text`/`click_desc`/`click_id` results report the matched node's `text`/`x`/`y` in `data`; a `/find` `matchedAncestor` field itself is still open]
20. Node `path` field in `/dump`/`/find` output — stable-ish re-location after re-dump without re-searching.
21. `find` with `visibleOnly:true` (has non-empty bounds + `visibleToUser`) — filters off-screen list items.
22. Regex text match: `textRegex` in FindQuery — "Order #1234" without brittle contains strings.
23. `dump` window selector (`?window=0|1|active`) — multi-window / split-screen dumps.
24. Bounds-relative child queries: find nodes *inside* a node id — scoped searches in dialogs.

## Shell (25–36)

25. Streaming shell (`POST /shell/stream`, chunked lines) — `logcat -v`/`top` without timeout-truncation.
26. Shell sessions: `POST /shell/open` → `sessionId`, reuse one `sh` process — `cd`/exports persist across calls.
27. `argv` array form `{"argv":[...]}` alongside `command` — kills quoting bugs in agent-generated commands.
28. Per-command `cwd` + `env` fields — no `cd x && export Y=… && cmd` string surgery.
29. `shell` action inside `/batch` already works [v0.1]; add `dependsOn` gating so step 3 runs only if step 2 `ok`.
30. Exit-code passthrough already in result; add `expectedExitCodes:[0,1]` — `grep` no-match isn't a failure.
31. Tail-follow mode: `{"follow":true,"lines":50}` — last N lines of a file/command, polled server-side.
32. `via:"auto"` already exists; add `via:"prefer-root"` with explicit refusal when root unavailable.
33. Shell output as base64 when non-UTF8 (`encoding:"base64"`) — binary-safe capture (dumpsys blobs).
34. Command allowlist/blocklist file (`agenthub-shell-policy.json`) — block `rm -rf /`, `reboot` by default.
35. Shell timeout already clamped 60 s; add `killAfter` grace + `timedOut` partial-output flag.
36. Background jobs: `{"background":true}` returns `jobId`; `GET /shell/jobs/:id` polls — long builds don't block the API.

## Batch / Concurrency (37–48)

37. Real `batch_open`/`batch_close` sessions with server-side buffering and atomic commit/abort.
38. Batch `retry:{times,backoffMs}` per item — transient "window not ready" shouldn't fail a 20-step flow.
39. Batch `assert` pseudo-actions (`{"action":"assert_text","text":…}`) — fail flow mid-batch on wrong screen.
40. Batch variables: capture `data` from item N as `$0.stdout` in item N+1 — true pipelines in one request.
41. Batch `stopOnError` exists [v0.1]; add `continueOnError` per-item override instead of one global flag.
42. Parallel batch lanes: `{"lane":1}` groups run concurrently (gestures still serialized by device lock).
43. Batch size limit already 50 [v0.1]; add streaming batches (`POST /batch/stream`) for >50 steps.
44. `batch_open` stub returns `ok:true` guidance today [v0.2-doc]: "use /batch" (see API.md) — no silent no-ops.
45. Idempotency keys on `/batch` (`Idempotency-Key` header) — safe retry after dropped connections.
46. Dry-run mode `{"dryRun":true}` — validate/parse a batch without executing anything.
47. Batch timeout (`timeoutMs` for whole batch) — a hung step can't wedge a 50-item flow forever.
48. Cross-request ordering token: `X-AgentHub-Seq` — client-assigned sequence so parallel callers stay deterministic.

## Reliability (49–60)

49. `/screenshot` returns `409 screenshot unavailable` instead of fake-ok empty payloads. [v0.2]
50. Device-required actions 409 when Accessibility is off (single `/action`); batch items `ok:false` per-item [v0.1].
51. Stale-tree guard: `tap` accepts `expectPkg`/`expectText` and fails fast if the foreground changed since `/find`.
52. Auto-retry one transient gesture failure server-side (re-dump → re-find centre → retap) for `click_*`.
53. `wait_until` timeouts return last-seen foreground + top texts in `data` — debuggable without a follow-up dump. [v0.2-ish]
54. Heartbeat companion: `/health` stats (`requests`/`errors`/`avgMs`) detect wedges without `/status` cost. [v0.2]
55. Watchdog: if dispatcher thread pool starves >N s, `/health` reports `degraded:true` with queue depth.
56. Exponential backoff guidance in client errors (`Retry-After` on 500) — agents stop hammering a dying service.
57. Request deadlines: `X-Deadline-Ms` header — server aborts queued gestures past deadline instead of late-firing taps.
58. Crash-proof JSON: fuzz-tested parser already tolerates junk [v0.1]; add property-based fuzz to CI.
59. Screen-off handling: `wake` action (`global:WAKEUP` exists) + auto-wake option on device actions.
60. Orientation lock query/action (`orientation:"portrait|landscape|unspecified"`) — kill rotation flakiness.

## Observability (61–72)

61. `GET /history` ring-buffer timeline (method/path/action/status/ok/durationMs) — "what did the agent actually do?" [v0.2]
62. `/health` counters `requests`/`errors`/`avgMs` since start. [v0.2]
63. Per-route latency histograms in `/history` entries (`routeStats` in `/status`).
64. `GET /screenshot` PNG+base64 JSON for vision agents; client CLI truncates display. [v0.2]
65. Action tracing IDs: `traceId` echoed in every `ActionResult` + `/history` — join client logs to server logs.
66. `/dump` diff mode (`?since=<seq>`) — only changed nodes, tiny payloads for polling loops.
67. Structured server log endpoint `GET /log?level=&tail=` — on-device logcat ring without shell.
68. Metrics scrape `GET /metrics` (Prometheus text) — requests/errors/latency per route.
69. Tapheatmap dump: record tap points to ring buffer, `GET /heatmap` — see where agents keep missing.
70. Session recording export: `/history` + screenshots zipped as `GET /session.zip` — reproducible bug reports.
71. `durationMs` already per-action [v0.1]; add `queueMs` (time waiting for device lock) to split latency sources.
72. Error taxonomy in history: `errorKind:"no_device|not_found|timeout|…"` (`no_accessibility|not_found|bad_request|timeout|unsupported|shell_error|device_false|internal`), not free-text only. [v0.3: `ActionResult.errorKind` + `/history` `seq`/`action`/`actionOk`/`error` entries]

## Security (73–82)

73. Loopback-only bind [v0.1] + optional shared-secret header (`X-AgentHub-Token`, env/prop configured) — other local apps can't drive UI blind. [v0.3 done: token-gated 401 `bad_request`, constant-time compare; Python client `token=`/`--token`/`AGENTHUB_TOKEN`]
74. Per-action capability gates: `allowShell:false`/`allowGlobal:false` in a server config file — least privilege per deployment.
75. Shell command policy (allowlist/blocklist, #34) with audit entries in `/history`.
76. Screenshot redaction hook: blur `FLAG_SECURE`/password-field regions before base64 encode.
77. Rate limiting per route (e.g. 20 taps/s) in dispatcher — runaway agent loops self-throttle.
78. Audit log integrity: chained hashes on `/history` entries — tamper-evident for shared test phones.
79. TLS option (`https` with self-signed cert pinning) for `adb forward` over untrusted hosts.
80. `adb forward` docs already warn host-loopback-only [v0.1]; add one-command `agenthub forward --check` guard script.
81. Capability advertisement in `/tools` (`security:{auth:false,shell:true}`) — agents self-check before assuming.
82. Automatic stop timer: server auto-exits after N idle minutes (configurable) — forgotten servers don't linger.

## UX / Setup (83–92)

83. Relative coords (`rel:true`, `xRel`/`yRel`) — same script, any screen size. [v0.2]
84. Python client gains `click_text/click_id/click_desc/scroll_to_text/wait_until/pinch/drag/history/screenshot`. [v0.2]
85. CLI subcommands for every new method incl. truncated `screenshot` output. [v0.2]
86. `GET /tools` self-description gains v0.2 routes/params — agents bootstrap from the server, not docs. [v0.2]
87. One-line setup script (`setup.ps1`/`setup.sh`): install APK, enable Accessibility via settings intent, `adb forward`.
88. First-run wizard page in MainActivity: live `/health` + Accessibility/Shizuku status checklist.
89. `agenthub.py --wait-ready` flag: polls `/health` until 200 (post-reboot flows).
90. Shell completion for CLI (`register-argcomplete`) — discoverability for humans.
91. Postman/curl collection file generated from `/openapi` — manual debugging without code.
92. QR/status notification in foreground service text showing `127.0.0.1:8712` + tap-to-open docs.

## Testing (93–100)

93. Dispatcher unit tests for every v0.2 action against fake facades (pinch/drag/wait_until paths). [NEXT]
94. Golden `/history` + `/health` stats tests (requests/errors/avgMs monotonicity). [NEXT]
95. Screenshot-shape contract test: 409 path + base64 round-trip on a fake capture. [NEXT]
96. Python client wire-format tests: assert each helper sends *only* documented fields. [NEXT]
97. CLI smoke test: `click-text`/`history`/`screenshot` print truncated JSON, exit codes correct.
98. Emulator E2E (CI `android-emulator-runner`): tap-by-id on a fixture app, scroll_to_text in a list. [v0.3: CI `emulator-smoke` job added via `android-emulator-runner` — installs APK and smoke-tests MainActivity; fixture tap-by-id/scroll_to_text steps still to extend]
99. Concurrency stress: parallel `/shell` + `/action` + batch — assert no gesture overlap, no deadlocks.
100. Fuzz: random JSON bodies to `/action`/`/batch` — server always answers JSON (never hangs/crashes).

## Top 5 next

- #93 [NEXT] Dispatcher tests for v0.2 actions — the contract is written; pin it with fakes before device QA.
- #95 [NEXT] Screenshot contract test (409 + base64) — vision agents depend on this exact shape.
- #61 [v0.2] `GET /history` — shipped in contract; next: verify ring-buffer cap + errorKind (#72).
- #17 `wait_idle` — complements `wait_until`; most remaining agent poll-loops collapse into it.
- #26 Shell sessions — `cd`/env persistence is the #1 shell ergonomics gap for dev workflows.
