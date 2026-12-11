"""Demo backend in Python + aiohttp (API.md section 4), a drop-in peer of the Java backend.

Usage:
    python backend-py/app.py --id P --port 9005 [--host 0.0.0.0] [--color "#00838f"]
                             [--delay-ms 0] [--max-concurrent 0]
"""

from __future__ import annotations

import argparse
import asyncio
import datetime
import json
import logging
import sys
import time
from pathlib import Path
from typing import Awaitable, Callable, Optional

import psutil
from aiohttp import WSCloseCode, WSMsgType, web

LOG = logging.getLogger("backend-py")

PUBLIC_DIR = (Path(__file__).resolve().parent.parent / "backend" / "src" / "main" / "resources" / "public").resolve()

DEFAULT_COLORS = {"A": "#1565c0", "B": "#2e7d32", "C": "#e65100", "D": "#6a1b9a"}

MAX_BODY_BYTES = 16 * 1024 * 1024  # LB limits.maxBodyBytes is 10 MiB; stay above it

CONTENT_TYPES = {
    ".html": "text/html; charset=utf-8",
    ".js": "application/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".ico": "image/x-icon",
}

BACKEND_KEY = web.AppKey("backend", object)


def default_color(backend_id: str) -> str:
    return DEFAULT_COLORS.get(backend_id.upper(), "#455a64")


def iso_now() -> str:
    return datetime.datetime.now().astimezone().isoformat(timespec="milliseconds")


def json_response(status: int, obj: object) -> web.Response:
    body = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return web.Response(status=status, body=body, headers={"Content-Type": "application/json; charset=utf-8"})


def text_response(status: int, text: str) -> web.Response:
    return web.Response(status=status, body=text.encode("utf-8"),
                        headers={"Content-Type": "text/plain; charset=utf-8"})


def parse_int(value: Optional[str]) -> Optional[int]:
    if value is None:
        return None
    try:
        return int(value.strip())
    except ValueError:
        return None


class Backend:
    """Per-process state: fault injection, counters, live WebSocket sessions."""

    def __init__(self, backend_id: str, color: str, delay_ms: int = 0, max_concurrent: int = 0):
        self.id = backend_id
        self.color = color
        self.delay_ms = delay_ms
        self.healthy = True
        self.request_count = 0
        self.start = time.monotonic()
        self.max_concurrent = max_concurrent
        self.semaphore = asyncio.Semaphore(max_concurrent) if max_concurrent > 0 else None
        self.in_flight = 0
        self.proc = psutil.Process()
        self.cpu_cores = psutil.cpu_count() or 1
        self.proc.cpu_percent(None)  # prime: the first /metrics call then measures since startup
        self.sessions: dict[web.WebSocketResponse, tuple[str, float]] = {}
        self.session_seq = 0
        self.ticker: Optional[asyncio.Task] = None
        self.pending_sends: set[asyncio.Task] = set()
        self.page_template: Optional[str] = None

    def uptime_sec(self) -> int:
        return int(time.monotonic() - self.start)

    # ------------------------------------------------------------- work wrapper

    async def work(self, request: web.Request,
                   fn: Callable[[web.Request], Awaitable[web.StreamResponse]]) -> web.StreamResponse:
        """Applies the finite capacity and the artificial delay, then counts the request."""
        self.in_flight += 1
        try:
            if self.semaphore is not None:
                async with self.semaphore:
                    return await self._delayed(request, fn)
            return await self._delayed(request, fn)
        finally:
            self.in_flight -= 1

    async def _delayed(self, request, fn):
        d = self.delay_ms
        if d > 0:
            await asyncio.sleep(d / 1000.0)
        self.request_count += 1
        return await fn(request)

    # ------------------------------------------------------------- handlers

    async def page(self, request: web.Request) -> web.StreamResponse:
        return await self.work(request, self._page)

    async def _page(self, request):
        if self.page_template is None:
            try:
                self.page_template = (PUBLIC_DIR / "index.html").read_text(encoding="utf-8")
            except OSError:
                self.page_template = "<h1>Served by {{ID}}</h1>"
        html = self.page_template.replace("{{ID}}", self.id).replace("{{COLOR}}", self.color)
        return web.Response(status=200, body=html.encode("utf-8"),
                            headers={"Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store"})

    async def static(self, request: web.Request) -> web.StreamResponse:
        rel = request.match_info.get("file", "")
        if rel == "" or rel.endswith("/"):
            rel += "index.html"
        if ".." in rel or "\\" in rel or ".." in request.raw_path or ":" in rel or rel.startswith("/"):
            return text_response(400, "400 Bad Request: invalid path\n")
        target = (PUBLIC_DIR / rel).resolve()
        try:
            target.relative_to(PUBLIC_DIR)
        except ValueError:
            return text_response(400, "400 Bad Request: invalid path\n")
        if not target.is_file():
            return text_response(404, "404 Not Found: " + request.path + "\n")
        ctype = CONTENT_TYPES.get(target.suffix.lower(), "application/octet-stream")
        return web.Response(status=200, body=target.read_bytes(),
                            headers={"Content-Type": ctype, "Cache-Control": "no-cache"})

    async def health(self, request: web.Request) -> web.StreamResponse:
        ok = self.healthy
        return json_response(200 if ok else 503, {"status": "UP" if ok else "DOWN", "id": self.id})

    async def info(self, request: web.Request) -> web.StreamResponse:
        return await self.work(request, self._info)

    async def _info(self, request):
        m = {
            "id": self.id,
            "color": self.color,
            "requestCount": self.request_count,
            "activeWsClients": len(self.sessions),
            "delayMs": self.delay_ms,
            "healthy": self.healthy,
            "uptimeSec": self.uptime_sec(),
            "forwardedFor": request.headers.get("X-Forwarded-For"),
            "requestId": request.headers.get("X-Request-Id"),
        }
        if request.query.get("chunked") == "1" and request.version >= (1, 1):
            body = json.dumps(m, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            resp = web.StreamResponse(status=200, headers={"Content-Type": "application/json; charset=utf-8"})
            resp.enable_chunked_encoding()
            await resp.prepare(request)
            half = len(body) // 2
            await resp.write(body[:half])
            await resp.write(body[half:])
            await resp.write_eof()
            return resp
        return json_response(200, m)

    async def headers(self, request: web.Request) -> web.StreamResponse:
        return await self.work(request, self._headers)

    async def _headers(self, request):
        m: dict[str, object] = {}
        for raw_name, raw_value in request.raw_headers:
            k = raw_name.decode("latin-1").lower()
            v = raw_value.decode("utf-8", errors="replace")
            prev = m.get(k)
            if prev is None:
                m[k] = v
            elif isinstance(prev, list):
                prev.append(v)
            else:
                m[k] = [prev, v]
        return json_response(200, m)

    async def slow(self, request: web.Request) -> web.StreamResponse:
        raw = request.query.get("ms", "0")
        ms = parse_int(raw)
        if ms is None:
            return text_response(400, "400 Bad Request: ms must be an integer\n")
        if ms < 0 or ms > 60000:
            return text_response(400, "400 Bad Request: ms must be 0..60000\n")
        self.request_count += 1
        await asyncio.sleep(ms / 1000.0)
        return json_response(200, {"id": self.id, "sleptMs": ms})

    async def echo(self, request: web.Request) -> web.StreamResponse:
        return await self.work(request, self._echo)

    async def _echo(self, request):
        body = await request.read()
        ct = request.headers.get("Content-Type") or "application/octet-stream"
        return web.Response(status=200, body=body, headers={"Content-Type": ct})

    async def metrics(self, request: web.Request) -> web.StreamResponse:
        """GET /metrics (API.md 4.5, D-020): no delay, no permit; only reads counters."""
        resp = json_response(200, self.metrics_snapshot())
        resp.headers["Cache-Control"] = "no-store"
        return resp

    def metrics_snapshot(self) -> dict:
        try:
            cpu: Optional[float] = min(1.0, max(0.0, self.proc.cpu_percent(None) / 100.0 / self.cpu_cores))
        except psutil.Error:
            cpu = None
        used = self.proc.memory_info().rss
        total = psutil.virtual_memory().total
        mem = min(1.0, max(0.0, used / total)) if total > 0 else 0.0
        return {
            "id": self.id,
            "ts": iso_now(),
            "cpu": cpu,
            "cpuCores": self.cpu_cores,
            "memUsedBytes": used,
            "memMaxBytes": total,
            "mem": mem,
            "inFlight": self.in_flight,
            "capacity": self.max_concurrent if self.max_concurrent > 0 else None,
            "requestCount": self.request_count,
            "uptimeSec": self.uptime_sec(),
        }

    @staticmethod
    def _forbid_through_lb(request: web.Request) -> Optional[web.Response]:
        if "X-Forwarded-For" in request.headers:
            return text_response(403, "403 Forbidden: admin endpoints must be called directly on the backend\n")
        return None

    async def admin_health(self, request: web.Request) -> web.StreamResponse:
        f = self._forbid_through_lb(request)
        if f is not None:
            return f
        state = request.query.get("state")
        if state not in ("up", "down"):
            return text_response(400, "400 Bad Request: state must be up or down\n")
        self.healthy = state == "up"
        LOG.info("backend %s healthy=%s", self.id, self.healthy)
        return json_response(200, {"id": self.id, "healthy": self.healthy})

    async def admin_delay(self, request: web.Request) -> web.StreamResponse:
        f = self._forbid_through_lb(request)
        if f is not None:
            return f
        ms = parse_int(request.query.get("ms"))
        if ms is None:
            return text_response(400, "400 Bad Request: ms must be an integer\n")
        if ms < 0 or ms > 60000:
            return text_response(400, "400 Bad Request: ms must be 0..60000\n")
        self.delay_ms = ms
        LOG.info("backend %s delayMs=%d", self.id, ms)
        return json_response(200, {"id": self.id, "delayMs": ms})

    # ------------------------------------------------------------- /ws/live

    async def live(self, request: web.Request) -> web.StreamResponse:
        ws = web.WebSocketResponse(max_msg_size=64 * 1024)
        await ws.prepare(request)
        self.session_seq += 1
        session_id = "s-%d" % self.session_seq
        self.sessions[ws] = (session_id, time.monotonic())
        try:
            await ws.send_str(self._dumps({
                "type": "welcome", "server": self.id, "color": self.color,
                "sessionId": session_id, "clientsOnServer": len(self.sessions),
            }))
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    reply = self._echo_reply(msg.data)
                    if reply is not None:
                        await ws.send_str(reply)
                elif msg.type == WSMsgType.ERROR:
                    break
        except (ConnectionError, RuntimeError, asyncio.CancelledError):
            pass
        finally:
            self.sessions.pop(ws, None)
        return ws

    def _echo_reply(self, data: str) -> Optional[str]:
        try:
            o = json.loads(data)
        except ValueError:
            return None
        if not isinstance(o, dict) or o.get("type") != "echo" or "text" not in o:
            return None
        text = o["text"]
        if isinstance(text, (dict, list)) or text is None:
            return None
        if not isinstance(text, str):
            text = json.dumps(text)
        return self._dumps({"type": "echo", "server": self.id, "text": text})

    @staticmethod
    def _dumps(obj: object) -> str:
        return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))

    async def _tick_loop(self) -> None:
        start = time.monotonic()
        n = 0
        while True:
            n += 1
            await asyncio.sleep(max(0.0, start + n - time.monotonic()))
            self.tick()

    def tick(self) -> None:
        now = time.monotonic()
        ts = iso_now()
        for ws, (_sid, opened) in list(self.sessions.items()):
            if ws.closed:
                continue
            payload = self._dumps({
                "type": "tick", "server": self.id, "ts": ts, "uptimeSec": int(now - self.start),
                "clientsOnServer": len(self.sessions), "sessionAgeSec": int(now - opened),
            })
            # one task per send so a slow client never delays the others
            t = asyncio.ensure_future(self._safe_send(ws, payload))
            self.pending_sends.add(t)
            t.add_done_callback(self.pending_sends.discard)

    async def _safe_send(self, ws: web.WebSocketResponse, payload: str) -> None:
        try:
            await ws.send_str(payload)
        except Exception:  # noqa: BLE001 - client gone; its handler cleans up
            self.sessions.pop(ws, None)

    # ------------------------------------------------------------- lifecycle

    async def on_startup(self, app: web.Application) -> None:
        self.ticker = asyncio.ensure_future(self._tick_loop())

    async def on_shutdown(self, app: web.Application) -> None:
        if self.ticker is not None:
            self.ticker.cancel()
        for ws in list(self.sessions):
            try:
                await ws.close(code=WSCloseCode.GOING_AWAY, message=b"server shutting down")
            except Exception:  # noqa: BLE001
                pass

    async def on_cleanup(self, app: web.Application) -> None:
        if self.ticker is not None:
            self.ticker.cancel()
            try:
                await self.ticker
            except (asyncio.CancelledError, Exception):  # noqa: BLE001
                pass
            self.ticker = None


@web.middleware
async def errors_middleware(request: web.Request, handler):
    """Turns aiohttp's 404/405/413 into plain-text bodies like the Java backend."""
    try:
        return await handler(request)
    except web.HTTPException as e:
        if e.status < 400:
            raise
        if e.status == 404:
            return text_response(404, "404 Not Found: " + request.path + "\n")
        resp = text_response(e.status, "%d %s\n" % (e.status, e.reason))
        for name in ("Allow", "Retry-After"):
            if name in e.headers:
                resp.headers[name] = e.headers[name]
        return resp


def create_app(backend_id: str, color: Optional[str] = None, delay_ms: int = 0, max_concurrent: int = 0) -> web.Application:
    b = Backend(backend_id, color or default_color(backend_id), delay_ms, max_concurrent)
    app = web.Application(middlewares=[errors_middleware], client_max_size=MAX_BODY_BYTES)
    app[BACKEND_KEY] = b

    async def served_by(request: web.Request, response: web.StreamResponse) -> None:
        response.headers["X-Served-By"] = b.id

    app.on_response_prepare.append(served_by)
    app.on_startup.append(b.on_startup)
    app.on_shutdown.append(b.on_shutdown)
    app.on_cleanup.append(b.on_cleanup)

    r = app.router
    r.add_get("/", b.page)
    r.add_get("/index.html", b.page)
    r.add_get("/static/{file:.*}", b.static)
    r.add_get("/health", b.health)
    r.add_get("/api/info", b.info)
    r.add_get("/api/headers", b.headers)
    r.add_get("/slow", b.slow)
    r.add_get("/metrics", b.metrics)
    r.add_post("/echo", b.echo)
    r.add_post("/admin/health", b.admin_health)
    r.add_post("/admin/delay", b.admin_delay)
    r.add_get("/ws/live", b.live)
    return app


def parse_args(argv: list[str]) -> argparse.Namespace:
    p = argparse.ArgumentParser(prog="backend-py", description="Demo backend (Python/aiohttp), API.md section 4")
    p.add_argument("--id", required=True)
    p.add_argument("--port", required=True, type=int)
    p.add_argument("--host", default="0.0.0.0")
    p.add_argument("--color", default=None)
    p.add_argument("--delay-ms", dest="delay_ms", type=int, default=0)
    p.add_argument("--max-concurrent", dest="max_concurrent", type=int, default=0)
    a = p.parse_args(argv)
    if not 0 <= a.port <= 65535:
        p.error("--port must be 0..65535")
    if not 0 <= a.delay_ms <= 60000:
        p.error("--delay-ms must be 0..60000")
    if a.max_concurrent < 0:
        p.error("--max-concurrent must be >= 0")
    if a.color is None:
        a.color = default_color(a.id)
    return a


def main(argv: Optional[list[str]] = None) -> int:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", datefmt="%H:%M:%S")
    logging.getLogger("aiohttp.access").setLevel(logging.WARNING)
    a = parse_args(sys.argv[1:] if argv is None else argv)
    app = create_app(a.id, a.color, a.delay_ms, a.max_concurrent)
    LOG.info("backend %s listening on %s:%d color=%s delayMs=%d maxConcurrent=%d",
             a.id, a.host, a.port, a.color, a.delay_ms, a.max_concurrent)
    try:
        web.run_app(app, host=a.host, port=a.port, print=None, shutdown_timeout=2.0)
    except OSError as e:
        print("error: cannot listen on %s:%d - %s" % (a.host, a.port, e), file=sys.stderr)
        return 1
    LOG.info("backend %s stopped", a.id)
    return 0


if __name__ == "__main__":
    sys.exit(main())
