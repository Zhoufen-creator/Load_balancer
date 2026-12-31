"""Demo console: the API behind the "Công cụ demo" drawer of the LB dashboard (http://localhost:8081).

It runs next to the LB in docker-compose and does what scripts/docker-demo.ps1 does:
  - generates traffic (single requests, steady background load, a burst with latency percentiles);
  - calls the backends' /admin endpoints (slow, CPU-heavy, failing health check);
  - kills / starts backend containers through the Docker socket (a real crash, not a flag).
Monitoring and LB settings live in the dashboard itself; this service has no page of its own.

Because it can kill containers, only the dashboard origins may call it from a browser (CORS + Origin check), and
POST bodies must be JSON (so a plain cross-site form cannot trigger an action).
"""
import asyncio
import json
import os
import random
import math
import time
from collections import deque

import aiohttp
from aiohttp import web

LB_URL = os.environ.get("LB_URL", "http://lb:8080")
ADMIN_URL = os.environ.get("ADMIN_URL", "http://lb:18081")
DOCKER_SOCK = os.environ.get("DOCKER_SOCK", "/var/run/docker.sock")
# id=host:port=container,...
BACKENDS = {}
for item in os.environ.get(
        "BACKENDS",
        "A=172.30.80.11:9001=ltm-backend-a,B=172.30.80.12:9002=ltm-backend-b,C=172.30.80.13:9003=ltm-backend-c").split(","):
    bid, addr, container = item.split("=")
    BACKENDS[bid] = {"addr": addr, "container": container}

DASHBOARD_ORIGINS = {o.strip() for o in os.environ.get(
    "DASHBOARD_ORIGINS", "http://localhost:8081,http://127.0.0.1:8081").split(",") if o.strip()}
DASHBOARD_URL = os.environ.get("DASHBOARD_URL", "http://localhost:8081")
WEAK_CPU_MS, NORMAL_CPU_MS, BASE_DELAY_MS = 15, 2, 20


def workload(task, mode):
    rng = random.Random(42)
    block = ["info"] * 4 + ["prime"] * 3 + ["resize"] * 2 + ["sleep"] if task == "mixed" else [task]
    while True:
        rng.shuffle(block)
        for name in block:
            path = "image/resize" if name == "resize" else name
            yield name, "/api/" + path + ("?mode=" + mode if name != "info" else "")


def now_ms():
    return int(time.time() * 1000)


class Console:
    def __init__(self):
        self.session = None          # LB snapshot, backend admin, traffic
        self.docker = None           # Docker Engine API over the unix socket
        self.containers = {bid: None for bid in BACKENDS}  # True running / False stopped / None unknown
        self.faults = {bid: {"delayMs": 0, "cpuWorkMs": 0, "healthy": True} for bid in BACKENDS}
        self.events = deque(maxlen=60)
        # traffic sent by this console
        self.client_ok = 0
        self.client_failed = 0
        self.latencies = deque(maxlen=20000)  # (t, ms)
        self.load_rps = 0
        self.load_plan = workload("info", "medium")
        self.load_task = None
        self.burst = None   # last burst result / progress

    # ---------- helpers ----------
    def event(self, text, kind="info"):
        self.events.appendleft({"t": now_ms(), "text": text, "kind": kind})

    async def admin_backend(self, bid, path):
        url = f"http://{BACKENDS[bid]['addr']}{path}"
        async with self.session.post(url, timeout=aiohttp.ClientTimeout(total=3)) as r:
            return r.status, await r.text()

    async def docker_call(self, method, path):
        async with self.docker.request(method, f"http://docker{path}", timeout=aiohttp.ClientTimeout(total=15)) as r:
            body = await r.read()
            return r.status, body

    async def one_request(self, session, path="/api/info"):
        t0 = time.perf_counter()
        try:
            async with session.get(LB_URL + path, timeout=aiohttp.ClientTimeout(total=10)) as r:
                await r.read()
                ms = (time.perf_counter() - t0) * 1000
                ok = 200 <= r.status < 400
                served = r.headers.get("X-Served-By")
        except Exception:
            ms, ok, served = (time.perf_counter() - t0) * 1000, False, None
        if ok:
            self.client_ok += 1
            self.latencies.append((time.time(), ms))
        else:
            self.client_failed += 1
        return ok, served, ms

    # ---------- background loops ----------
    async def current_algorithm(self):
        try:
            async with self.session.get(ADMIN_URL + "/api/snapshot", timeout=aiohttp.ClientTimeout(total=2)) as r:
                return (await r.json(content_type=None)).get("algorithm")
        except Exception:
            return None

    async def poll_containers(self):
        while True:
            for bid, info in BACKENDS.items():
                try:
                    status, body = await self.docker_call("GET", f"/containers/{info['container']}/json")
                    running = json.loads(body)["State"]["Running"] if status == 200 else None
                except Exception:
                    running = None
                prev = self.containers[bid]
                if prev is True and running is False:
                    self.faults[bid] = {"delayMs": 0, "cpuWorkMs": 0, "healthy": True}
                self.containers[bid] = running
                if running:
                    # the backend is the source of truth for delay / health (survives a console restart)
                    try:
                        async with self.session.get(f"http://{info['addr']}/api/info",
                                                    timeout=aiohttp.ClientTimeout(total=1)) as r:
                            data = await r.json(content_type=None)
                        self.faults[bid]["delayMs"] = int(data.get("delayMs") or 0)
                        self.faults[bid]["healthy"] = bool(data.get("healthy", True))
                    except Exception:
                        pass
            await asyncio.sleep(1.5)

    # ---------- traffic ----------
    async def run_load(self):
        connector = aiohttp.TCPConnector(limit=128)
        sem = asyncio.Semaphore(128)
        async with aiohttp.ClientSession(connector=connector) as s:
            async def fire(path):
                try:
                    await self.one_request(s, path)
                finally:
                    sem.release()
            next_at = time.perf_counter()
            while self.load_rps > 0:
                await sem.acquire()
                if not self.load_rps:
                    sem.release()
                    break
                asyncio.create_task(fire(next(self.load_plan)[1]))
                next_at += 1.0 / self.load_rps
                delay = next_at - time.perf_counter()
                if delay > 0:
                    await asyncio.sleep(delay)
                elif delay < -1:          # fell behind (server slow): don't burst to catch up
                    next_at = time.perf_counter()

    async def run_burst(self, n, conc, plan, task, mode):
        lat, served, failed = [], {}, 0
        times = {}
        queue = iter(range(n))
        t0 = time.perf_counter()
        connector = aiohttp.TCPConnector(limit=conc)
        async with aiohttp.ClientSession(connector=connector) as s:
            async def worker():
                nonlocal failed
                for _ in queue:
                    kind, path = next(plan)
                    ok, by, ms = await self.one_request(s, path)
                    if ok:
                        times.setdefault(kind, []).append(ms)
                        lat.append(ms)
                        served[by] = served.get(by, 0) + 1
                    else:
                        failed += 1
                    self.burst["done"] += 1
            await asyncio.gather(*(worker() for _ in range(conc)))
        dur = time.perf_counter() - t0
        lat.sort()
        def pct(p, values=lat):
            return round(values[math.ceil(p / 100 * len(values)) - 1], 1) if values else None
        ok = len(lat)
        self.burst = {
            "running": False, "n": n, "concurrency": conc, "done": n, "ok": ok, "failed": failed,
            "seconds": round(dur, 2), "rps": round(n / dur, 1) if dur else None,
            "p50": pct(50), "p95": pct(95), "p99": pct(99),
            "task": task, "mode": mode, "taskP95": {k: pct(95, sorted(v)) for k, v in times.items()},
            "share": {k: round(v * 100 / ok, 1) for k, v in sorted(served.items()) if k} if ok else {},
            "algorithm": await self.current_algorithm(), "at": now_ms(),
        }
        share = ", ".join(f"{k} {v}%" for k, v in self.burst["share"].items())
        self.event(f"Tải mạnh xong: {ok}/{n} thành công, p95 {self.burst['p95']} ms. Chia: {share}",
                   "good" if failed == 0 else "critical")

    # ---------- actions ----------
    async def act(self, a):
        name = a.get("action")
        if name in ("hit", "load", "burst"):
            task, mode = a.get("task", "info"), a.get("mode", "medium")
            plan = workload(task, mode)
            # Validate before scheduling asynchronous work.
            if task not in ("info", "prime", "resize", "sleep", "mixed") or mode not in ("light", "medium", "heavy"):
                raise web.HTTPBadRequest(text="Invalid task or mode")
        bid = (a.get("id") or "").upper()
        if bid and bid not in BACKENDS:
            raise web.HTTPBadRequest(text=f"unknown server {bid}")

        if name == "hit":
            n = max(1, min(30, int(a.get("n", 9))))
            seq = []
            async with aiohttp.ClientSession() as s:
                for _ in range(n):
                    kind, path = next(plan)
                    ok, by, ms = await self.one_request(s, path)
                    seq.append({"ok": ok, "by": by, "ms": round(ms, 1), "task": kind})
            self.event("Gửi thử %d request: %s" % (n, " ".join(x["by"] or "✗" for x in seq)))
            return {"sequence": seq}

        if name == "load":
            rps = max(0, min(500, int(a.get("rps", 0))))
            was = self.load_rps
            self.load_plan = plan
            self.load_rps = rps
            if rps and (self.load_task is None or self.load_task.done()):
                self.load_task = asyncio.create_task(self.run_load())
            if rps and not was:
                self.event(f"Bắt đầu tải nền {rps} request/giây")
            elif rps and was != rps:
                self.event(f"Tải nền đổi thành {rps} request/giây")
            elif not rps and was:
                self.event("Dừng tải nền")
            return {"rps": rps}

        if name == "burst":
            if self.burst and self.burst.get("running"):
                raise web.HTTPConflict(text="burst already running")
            n = max(10, min(20000, int(a.get("n", 2000))))
            conc = max(1, min(64, int(a.get("concurrency", 16))))
            self.event(f"Bắt đầu tải mạnh: {n} request, {conc} luồng song song")
            self.burst = {"running": True, "n": n, "concurrency": conc, "done": 0}
            asyncio.create_task(self.run_burst(n, conc, plan, task, mode))
            return {"started": True}

        if name in ("kill", "revive"):
            c = BACKENDS[bid]["container"]
            # log first: the LB may notice the crash before Docker's kill call returns
            if name == "kill":
                self.event(f"Tắt đột ngột server {bid} (kill container, như máy chủ bị sập)", "serious")
            else:
                self.event(f"Bật lại server {bid}")
            status, body = await self.docker_call("POST", f"/containers/{c}/{'kill' if name == 'kill' else 'start'}")
            if status not in (204, 304):
                self.event(f"Docker không thực hiện được lệnh trên server {bid} ({status})", "critical")
                raise web.HTTPBadGateway(text=f"docker: {status} {body[:200]!r}")
            self.faults[bid] = {"delayMs": 0, "cpuWorkMs": 0, "healthy": True}
            self.containers[bid] = name == "revive"
            return {"ok": True}

        if name in ("slow", "fast"):
            ms = int(a.get("ms", 300)) if name == "slow" else 0
            st, txt = await self.admin_backend(bid, f"/admin/delay?ms={ms}")
            if st != 200:
                raise web.HTTPBadGateway(text=txt)
            self.faults[bid]["delayMs"] = ms
            self.event(f"Server {bid} trả lời chậm thêm {ms} ms" if ms else f"Server {bid} hết chậm",
                       "serious" if ms else "info")
            return {"ok": True}

        if name in ("sick", "heal"):
            state = "down" if name == "sick" else "up"
            st, txt = await self.admin_backend(bid, f"/admin/health?state={state}")
            if st != 200:
                raise web.HTTPBadGateway(text=txt)
            self.faults[bid]["healthy"] = name == "heal"
            self.event(f"Server {bid} báo health check hỏng (tiến trình vẫn chạy)" if name == "sick"
                       else f"Server {bid} báo health check bình thường", "serious" if name == "sick" else "info")
            return {"ok": True}

        if name == "weak":
            for b in BACKENDS:
                cpu = WEAK_CPU_MS if b == bid else NORMAL_CPU_MS
                await self.admin_backend(b, f"/admin/cpu-work?ms={cpu}")
                await self.admin_backend(b, f"/admin/delay?ms={BASE_DELAY_MS}")
                self.faults[b].update({"cpuWorkMs": cpu, "delayMs": BASE_DELAY_MS})
            self.event(f"Kịch bản server yếu: mỗi request ở {bid} tốn {WEAK_CPU_MS} ms CPU, "
                       f"các server khác {NORMAL_CPU_MS} ms (tất cả chờ thêm {BASE_DELAY_MS} ms)", "serious")
            return {"ok": True}

        if name == "reset":
            for b, info in BACKENDS.items():
                if self.containers.get(b) is False:
                    await self.docker_call("POST", f"/containers/{info['container']}/start")
                    self.containers[b] = True
            await asyncio.sleep(0.8)
            for b in BACKENDS:
                for path in ("/admin/delay?ms=0", "/admin/cpu-work?ms=0", "/admin/health?state=up"):
                    try:
                        await self.admin_backend(b, path)
                    except Exception:
                        pass  # just started, may not listen yet: it starts with defaults anyway
                self.faults[b] = {"delayMs": 0, "cpuWorkMs": 0, "healthy": True}
            self.event("Khôi phục tất cả: bật lại server đã tắt, bỏ chậm, bỏ tải CPU, health bình thường", "good")
            return {"ok": True}

        if name == "clear":
            if self.burst and self.burst.get("running"):
                raise web.HTTPConflict(text="Đợi tải mạnh hoàn tất trước khi xoá số liệu")
            self.client_ok = self.client_failed = 0
            self.latencies.clear()
            self.events.clear()
            self.burst = None
            self.event("Đã xoá số liệu của công cụ demo")
            return {"ok": True}

        raise web.HTTPBadRequest(text=f"unknown action {name}")

    # ---------- state for the dashboard drawer ----------
    def state(self):
        cutoff = time.time() - 10
        recent = sorted(ms for t, ms in self.latencies if t >= cutoff)
        p95 = round(recent[min(len(recent) - 1, int(0.95 * len(recent)))], 1) if recent else None
        return {
            "now": now_ms(),
            "backends": [{"id": bid, "container": self.containers.get(bid), "faults": self.faults.get(bid, {})}
                         for bid in BACKENDS],
            "client": {"ok": self.client_ok, "failed": self.client_failed, "p95": p95, "loadRps": self.load_rps},
            "burst": self.burst,
            "events": list(self.events)[:25],
        }


console = Console()


async def on_startup(app):
    console.session = aiohttp.ClientSession()
    console.docker = aiohttp.ClientSession(connector=aiohttp.UnixConnector(path=DOCKER_SOCK))
    app["tasks"] = [asyncio.create_task(console.poll_containers())]


async def on_cleanup(app):
    console.load_rps = 0
    for t in app["tasks"]:
        t.cancel()
    await console.session.close()
    await console.docker.close()


async def get_state(request):
    return web.json_response(console.state(), headers={"Cache-Control": "no-store"})


async def post_action(request):
    if request.content_type != "application/json":
        raise web.HTTPUnsupportedMediaType(text="Content-Type must be application/json")
    try:
        body = await request.json()
    except Exception:
        raise web.HTTPBadRequest(text="JSON body required")
    try:
        result = await console.act(body)
    except web.HTTPException:
        raise
    except Exception as e:  # backend down, docker unreachable, ...
        return web.json_response({"ok": False, "error": f"{type(e).__name__}: {e}"}, status=502)
    return web.json_response({"ok": True, **(result or {})})


async def index(request):
    """No page here any more: the demo tools are the drawer of the LB dashboard."""
    raise web.HTTPFound(DASHBOARD_URL + "/?demo")


@web.middleware
async def cors(request, handler):
    """Browser calls only from the dashboard origins; requests without Origin (curl, scripts) are allowed."""
    origin = request.headers.get("Origin")
    allowed = origin in DASHBOARD_ORIGINS
    if origin and not allowed and request.method != "GET":
        raise web.HTTPForbidden(text=f"origin {origin} not allowed")
    if request.method == "OPTIONS":
        resp = web.Response(status=204 if allowed else 403)
    else:
        resp = await handler(request)
    if allowed:
        resp.headers["Access-Control-Allow-Origin"] = origin
        resp.headers["Access-Control-Allow-Methods"] = "GET, POST"
        resp.headers["Access-Control-Allow-Headers"] = "Content-Type"
        resp.headers["Vary"] = "Origin"
    return resp


def main():
    app = web.Application(middlewares=[cors])
    app.on_startup.append(on_startup)
    app.on_cleanup.append(on_cleanup)
    app.router.add_get("/", index)
    app.router.add_get("/api/state", get_state)
    app.router.add_post("/api/action", post_action)
    app.router.add_route("OPTIONS", "/api/action", post_action)  # answered by the cors middleware
    web.run_app(app, host="0.0.0.0", port=int(os.environ.get("PORT", "8090")), print=lambda *_: None)


if __name__ == "__main__":
    main()
