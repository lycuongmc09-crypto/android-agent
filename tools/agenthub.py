#!/usr/bin/env python3
"""AgentHub client (stdlib only).

Talks to the on-device AgentHub HTTP server (loopback, port 8712).
See docs/API.md for the endpoint reference.

Library:
    from agenthub import AgentHub
    hub = AgentHub()                       # http://127.0.0.1:8712
    hub = AgentHub(token="...")            # v0.3: sends X-AgentHub-Token
                                           # (or set env AGENTHUB_TOKEN)
    hub.tap(500, 800)
    hub.find(textContains="Sign in", clickableOnly=True)
    hub.shell("getprop ro.build.version.release")

CLI:
    python tools/agenthub.py [--base URL] [--token TOKEN] health
    python tools/agenthub.py shell "id"
    python tools/agenthub.py tap 500 800
    python tools/agenthub.py find --textContains "Sign in" --clickable-only
    python tools/agenthub.py batch --json '{"actions":[{"action":"wait","waitMs":100}]}'
    python tools/agenthub.py click-text "Sign in"
    python tools/agenthub.py scroll-to-text "Settings" --max-swipes 8
    python tools/agenthub.py wait-until --text "Home" --timeout-ms 5000
    python tools/agenthub.py pinch 540 1200 2.0
    python tools/agenthub.py screenshot   # prints truncated base64
"""
import argparse
import json
import os
import sys
import urllib.error
import urllib.request

DEFAULT_BASE = "http://127.0.0.1:8712"


class AgentHubError(Exception):
    """HTTP-level failure: carries the status code and parsed body."""

    def __init__(self, status, payload):
        self.status = status
        self.payload = payload
        msg = payload.get("error") or payload.get("message") if isinstance(payload, dict) else None
        super().__init__("HTTP %s: %s" % (status, msg or payload))


class AgentHub:
    def __init__(self, base=DEFAULT_BASE, timeout=30, token=""):
        self.base = base.rstrip("/")
        self.timeout = timeout
        # v0.3 shared-secret auth: sent as X-AgentHub-Token when set.
        # Empty token falls back to the AGENTHUB_TOKEN environment variable.
        self.token = token or os.environ.get("AGENTHUB_TOKEN", "")

    # -- transport -----------------------------------------------------------

    def request(self, method, path, body=None):
        """Return (status, parsed-json). Raises AgentHubError on HTTP errors."""
        data = None
        headers = {"Accept": "application/json"}
        if self.token:
            headers["X-AgentHub-Token"] = self.token
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                return resp.status, self._parse(resp.read())
        except urllib.error.HTTPError as e:
            raise AgentHubError(e.code, self._parse(e.read())) from e

    @staticmethod
    def _parse(raw):
        text = raw.decode("utf-8", "replace")
        try:
            return json.loads(text)
        except ValueError:
            return {"raw": text}

    def _call(self, method, path, body=None):
        return self.request(method, path, body)[1]

    # -- endpoints (see docs/API.md) ------------------------------------------

    def health(self):
        return self._call("GET", "/health")

    def status(self):
        return self._call("GET", "/status")

    def tools(self):
        return self._call("GET", "/tools")

    def dump(self):
        return self._call("GET", "/dump")

    def find(self, query=None, **kw):
        """POST /find. Pass a FindQuery dict and/or fields as keywords
        (text, textContains, contentDesc, resourceIdContains, ...)."""
        q = dict(query or {})
        q.update(kw)
        return self._call("POST", "/find", {"query": q})

    def action(self, action, **kw):
        """POST /action with a RemoteCommand body, e.g. action="tap", x=1, y=2."""
        body = {"action": action}
        body.update(kw)
        return self._call("POST", "/action", body)

    def batch(self, actions, stop_on_error=False):
        """POST /batch: list of action bodies (each with an "action" field),
        executed sequentially in order. Returns per-action results."""
        body = {"actions": list(actions)}
        if stop_on_error:
            body["stopOnError"] = True
        return self._call("POST", "/batch", body)

    def shell(self, command, timeout_ms=None, via=None, **kw):
        body = {"command": command, "shellCommand": command}
        if timeout_ms is not None:
            body["timeoutMs"] = timeout_ms
        if via is not None:
            body["via"] = via
        body.update(kw)
        return self._call("POST", "/shell", body)

    # -- convenience wrappers over /action -------------------------------------

    def tap(self, x, y):
        return self.action("tap", x=x, y=y)

    def swipe(self, x1, y1, x2, y2, duration_ms=None):
        kw = {}
        if duration_ms is not None:
            kw["durationMs"] = duration_ms
        return self.action("swipe", x=x1, y=y1, x2=x2, y2=y2, **kw)

    def type_text(self, text):
        return self.action("type_text", text=text)

    def key(self, code):
        # The dispatcher reads the "key" field for action=key (see docs/API.md).
        return self.action("key", key=str(code), code=str(code))

    def launch(self, package):
        return self.action("launch", package=package, packageName=package)

    def wait(self, ms):
        return self.action("wait", waitMs=int(ms), durationMs=int(ms))

    # -- v0.2 helpers ---------------------------------------------------------
    # Each sends ONLY the canonical documented fields for its action/route
    # (see docs/API.md "v0.2 additions"); no legacy/duplicate aliases.

    def click_text(self, text):
        """POST /action {"action":"click_text","text":...} (exact match)."""
        return self.action("click_text", text=text)

    def click_id(self, resource_id):
        """POST /action {"action":"click_id","resourceId":...}."""
        return self.action("click_id", resourceId=resource_id)

    def click_desc(self, desc):
        """POST /action {"action":"click_desc","contentDesc":...}."""
        return self.action("click_desc", contentDesc=desc)

    def scroll_to_text(self, text, max_swipes=8):
        """POST /action {"action":"scroll_to_text","text":...,"maxSwipes":...}."""
        return self.action("scroll_to_text", text=text, maxSwipes=int(max_swipes))

    def wait_until(self, text=None, package=None, timeout_ms=5000):
        """POST /action {"action":"wait_until",...}. Only non-None fields sent."""
        body = {}
        if text is not None:
            body["text"] = text
        if package is not None:
            body["packageName"] = package
        if timeout_ms is not None:
            body["timeoutMs"] = int(timeout_ms)
        return self.action("wait_until", **body)

    def history(self):
        """GET /history — recent requests (see docs/API.md)."""
        return self._call("GET", "/history")

    def screenshot(self):
        """GET /screenshot — returns the parsed dict.

        v0.3 shape: {"ok":true,"action":"SCREENSHOT","encoding":"base64",
        "mime":"image/png","bytes":N,"data":"<base64 PNG>"} — the image
        bytes are in the top-level `data` field. Callers that print it
        should truncate (the CLI does). Raises AgentHubError on HTTP
        errors (e.g. 409 with errorKind "unsupported" when unavailable)."""
        return self._call("GET", "/screenshot")

    def pinch(self, x, y, scale):
        """POST /action {"action":"pinch","x":...,"y":...,"scale":...}."""
        return self.action("pinch", x=x, y=y, scale=scale)

    def drag(self, x1, y1, x2, y2, duration_ms=None):
        """POST /action {"action":"drag","x":..,"y":..,"x2":..,"y2":..[,durationMs]}."""
        kw = {}
        if duration_ms is not None:
            kw["durationMs"] = duration_ms
        return self.action("drag", x=x1, y=y1, x2=x2, y2=y2, **kw)


# -- CLI -----------------------------------------------------------------------


def _truncate(obj, limit=120):
    """Recursively truncate long strings (e.g. screenshot base64) for display."""
    if isinstance(obj, str) and len(obj) > limit:
        return obj[:limit] + "...<%d chars>" % len(obj)
    if isinstance(obj, dict):
        return {k: _truncate(v, limit) for k, v in obj.items()}
    if isinstance(obj, list):
        return [_truncate(v, limit) for v in obj]
    return obj


def _add_find_args(p):
    p.add_argument("--text")
    p.add_argument("--text-contains", dest="textContains")
    p.add_argument("--content-desc", dest="contentDesc")
    p.add_argument("--desc-contains", dest="contentDescContains")
    p.add_argument("--id", dest="resourceId")
    p.add_argument("--id-contains", dest="resourceIdContains")
    p.add_argument("--class-contains", dest="classNameContains")
    p.add_argument("--clickable-only", action="store_true", dest="clickableOnly")
    p.add_argument("--exact", action="store_true")
    p.add_argument("--max-results", type=int, dest="maxResults")


def main(argv=None):
    ap = argparse.ArgumentParser(prog="agenthub.py", description="AgentHub HTTP client")
    ap.add_argument("--base", default=DEFAULT_BASE)
    ap.add_argument("--timeout", type=float, default=30)
    ap.add_argument("--token", default=os.environ.get("AGENTHUB_TOKEN", ""),
                    help="v0.3 shared-secret token (or env AGENTHUB_TOKEN)")
    sub = ap.add_subparsers(dest="cmd", required=True)

    sub.add_parser("health")
    sub.add_parser("status")
    sub.add_parser("tools")
    sub.add_parser("dump")

    p = sub.add_parser("find")
    _add_find_args(p)

    p = sub.add_parser("action")
    p.add_argument("action")
    p.add_argument("--json", default="{}", help="extra JSON fields for the action body")

    p = sub.add_parser("batch")
    p.add_argument("--json", required=True, help='e.g. \'{"actions":[{"action":"tap","x":1,"y":2}]}\'')

    p = sub.add_parser("shell")
    p.add_argument("command")
    p.add_argument("--timeout-ms", type=int, dest="timeout_ms")
    p.add_argument("--via", choices=["auto", "local", "shizuku"])

    p = sub.add_parser("tap")
    p.add_argument("x", type=float)
    p.add_argument("y", type=float)

    p = sub.add_parser("swipe")
    p.add_argument("x1", type=float)
    p.add_argument("y1", type=float)
    p.add_argument("x2", type=float)
    p.add_argument("y2", type=float)
    p.add_argument("--duration-ms", type=int, dest="duration_ms")

    p = sub.add_parser("type")
    p.add_argument("text", nargs="+")

    p = sub.add_parser("key")
    p.add_argument("code")

    p = sub.add_parser("launch")
    p.add_argument("package")

    p = sub.add_parser("wait")
    p.add_argument("ms", type=int)

    p = sub.add_parser("click-text")
    p.add_argument("text")

    p = sub.add_parser("click-id")
    p.add_argument("id")

    p = sub.add_parser("scroll-to-text")
    p.add_argument("text")
    p.add_argument("--max-swipes", type=int, default=8, dest="max_swipes")

    p = sub.add_parser("wait-until")
    p.add_argument("--text")
    p.add_argument("--package")
    p.add_argument("--timeout-ms", type=int, default=5000, dest="timeout_ms")

    sub.add_parser("history")
    sub.add_parser("screenshot")

    p = sub.add_parser("pinch")
    p.add_argument("x", type=float)
    p.add_argument("y", type=float)
    p.add_argument("scale", type=float)

    p = sub.add_parser("drag")
    p.add_argument("x1", type=float)
    p.add_argument("y1", type=float)
    p.add_argument("x2", type=float)
    p.add_argument("y2", type=float)
    p.add_argument("--duration-ms", type=int, dest="duration_ms")

    args = ap.parse_args(argv)
    hub = AgentHub(args.base, timeout=args.timeout, token=args.token)
    try:
        if args.cmd == "health":
            result = hub.health()
        elif args.cmd == "status":
            result = hub.status()
        elif args.cmd == "tools":
            result = hub.tools()
        elif args.cmd == "dump":
            result = hub.dump()
        elif args.cmd == "find":
            kw = {k: v for k, v in vars(args).items()
                  if k not in ("cmd", "base", "timeout", "token") and v not in (None, False)}
            result = hub.find(**kw)
        elif args.cmd == "action":
            result = hub.action(args.action, **json.loads(args.json))
        elif args.cmd == "batch":
            body = json.loads(args.json)
            result = hub.batch(body.get("actions") or body)
        elif args.cmd == "shell":
            result = hub.shell(args.command, timeout_ms=args.timeout_ms, via=args.via)
        elif args.cmd == "tap":
            result = hub.tap(args.x, args.y)
        elif args.cmd == "swipe":
            result = hub.swipe(args.x1, args.y1, args.x2, args.y2, duration_ms=args.duration_ms)
        elif args.cmd == "type":
            result = hub.type_text(" ".join(args.text))
        elif args.cmd == "key":
            result = hub.key(args.code)
        elif args.cmd == "launch":
            result = hub.launch(args.package)
        elif args.cmd == "wait":
            result = hub.wait(args.ms)
        elif args.cmd == "click-text":
            result = hub.click_text(args.text)
        elif args.cmd == "click-id":
            result = hub.click_id(args.id)
        elif args.cmd == "scroll-to-text":
            result = hub.scroll_to_text(args.text, max_swipes=args.max_swipes)
        elif args.cmd == "wait-until":
            result = hub.wait_until(text=args.text, package=args.package,
                                    timeout_ms=args.timeout_ms)
        elif args.cmd == "history":
            result = hub.history()
        elif args.cmd == "screenshot":
            result = _truncate(hub.screenshot())
        elif args.cmd == "pinch":
            result = hub.pinch(args.x, args.y, args.scale)
        elif args.cmd == "drag":
            result = hub.drag(args.x1, args.y1, args.x2, args.y2,
                              duration_ms=args.duration_ms)
        else:  # pragma: no cover - argparse enforces the choices
            ap.error("unknown command")
    except AgentHubError as e:
        print(json.dumps(e.payload, indent=2, ensure_ascii=False), file=sys.stderr)
        print("HTTP %s" % e.status, file=sys.stderr)
        return 1
    except Exception as e:  # connection refused etc.
        print("error: %s" % e, file=sys.stderr)
        return 1

    print(json.dumps(result, indent=2, ensure_ascii=False))
    return 0 if not (isinstance(result, dict) and result.get("ok") is False) else 1


if __name__ == "__main__":
    sys.exit(main())
