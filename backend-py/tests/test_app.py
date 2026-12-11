"""Tests for backend-py/app.py (API.md section 4). Run: python -m unittest discover -s backend-py/tests"""

import asyncio
import json
import sys
import time
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from aiohttp import WSMsgType  # noqa: E402
from aiohttp.test_utils import AioHTTPTestCase, TestClient, TestServer  # noqa: E402

import app as backend  # noqa: E402


async def raw_request(port: int, request: bytes) -> bytes:
    """Sends raw bytes (no client-side path normalisation) and reads until the server closes."""
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    writer.write(request)
    await writer.drain()
    data = await asyncio.wait_for(reader.read(), 5)
    writer.close()
    return data


class BackendHttpTest(AioHTTPTestCase):
    async def get_application(self):
        return backend.create_app("P")

    # --- /health, X-Served-By, Content-Length -------------------------------------------

    async def test_health_up_then_down_then_up(self):
        r = await self.client.get("/health")
        self.assertEqual(200, r.status)
        self.assertEqual({"status": "UP", "id": "P"}, await r.json())
        r = await self.client.post("/admin/health?state=down")
        self.assertEqual(200, r.status)
        self.assertEqual({"id": "P", "healthy": False}, await r.json())
        r = await self.client.get("/health")
        self.assertEqual(503, r.status)
        self.assertEqual({"status": "DOWN", "id": "P"}, await r.json())
        r = await self.client.post("/admin/health?state=up")
        self.assertEqual(200, r.status)
        self.assertEqual(200, (await self.client.get("/health")).status)

    async def test_every_response_has_served_by_and_content_length(self):
        cases = [
            ("GET", "/"), ("GET", "/index.html"), ("GET", "/static/live.js"), ("GET", "/health"),
            ("GET", "/api/info"), ("GET", "/api/headers"), ("GET", "/slow?ms=0"), ("POST", "/echo"),
            ("POST", "/admin/delay?ms=0"), ("POST", "/admin/health?state=up"), ("GET", "/nope"),
            ("POST", "/health"), ("GET", "/slow?ms=x"), ("POST", "/admin/delay?ms=-1"),
            ("GET", "/static/missing.js"),
        ]
        for method, path in cases:
            with self.subTest(method=method, path=path):
                r = await self.client.request(method, path)
                await r.read()
                self.assertEqual("P", r.headers.get("X-Served-By"))
                self.assertIn("Content-Length", r.headers)
                self.assertNotIn("Transfer-Encoding", r.headers)
                self.assertEqual(int(r.headers["Content-Length"]), len(await r.read()))

    async def test_info_fields_and_chunked(self):
        r = await self.client.get("/api/info", headers={"X-Forwarded-For": "10.0.0.9", "X-Request-Id": "rid-1"})
        self.assertEqual(200, r.status)
        body = await r.json()
        self.assertEqual(["id", "color", "requestCount", "activeWsClients", "delayMs", "healthy",
                          "uptimeSec", "forwardedFor", "requestId"], list(body.keys()))
        self.assertEqual("P", body["id"])
        self.assertEqual("#455a64", body["color"])
        self.assertEqual(1, body["requestCount"])
        self.assertEqual(0, body["activeWsClients"])
        self.assertEqual(0, body["delayMs"])
        self.assertTrue(body["healthy"])
        self.assertEqual("10.0.0.9", body["forwardedFor"])
        self.assertEqual("rid-1", body["requestId"])

        r = await self.client.get("/api/info")
        self.assertIsNone((await r.json())["forwardedFor"])

        r = await self.client.get("/api/info?chunked=1")
        self.assertEqual(200, r.status)
        self.assertEqual("chunked", r.headers.get("Transfer-Encoding"))
        self.assertNotIn("Content-Length", r.headers)
        self.assertEqual("P", r.headers.get("X-Served-By"))
        self.assertEqual(3, (await r.json())["requestCount"])

    async def test_chunked_wire_format(self):
        data = await raw_request(self.server.port,
                                 b"GET /api/info?chunked=1 HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        head, _, body = data.partition(b"\r\n\r\n")
        self.assertIn(b"transfer-encoding: chunked", head.lower())
        self.assertNotIn(b"content-length", head.lower())
        self.assertTrue(body.endswith(b"0\r\n\r\n"))

    async def test_headers_lowercase_and_repeated_as_array(self):
        data = await raw_request(self.server.port,
                                 b"GET /api/headers HTTP/1.1\r\nHost: x\r\nX-Multi: one\r\n"
                                 b"X-MULTI: two\r\nX-Custom-Thing: v\r\nConnection: close\r\n\r\n")
        head, _, body = data.partition(b"\r\n\r\n")
        self.assertTrue(head.startswith(b"HTTP/1.1 200"))
        m = json.loads(body)
        self.assertEqual(["one", "two"], m["x-multi"])
        self.assertEqual("v", m["x-custom-thing"])
        self.assertEqual("x", m["host"])
        self.assertTrue(all(k == k.lower() for k in m))

    async def test_echo_returns_body_and_content_type(self):
        payload = b'{"hello":"world","n":[1,2,3]}'
        r = await self.client.post("/echo", data=payload, headers={"Content-Type": "application/x-test; charset=utf-8"})
        self.assertEqual(200, r.status)
        self.assertEqual(payload, await r.read())
        self.assertEqual("application/x-test; charset=utf-8", r.headers["Content-Type"])
        self.assertEqual(str(len(payload)), r.headers["Content-Length"])

        blob = bytes(range(256)) * 400
        r = await self.client.post("/echo", data=blob, headers={"Content-Type": "application/octet-stream"})
        self.assertEqual(blob, await r.read())

    async def test_slow_and_bad_parameters(self):
        r = await self.client.get("/slow?ms=50")
        self.assertEqual({"id": "P", "sleptMs": 50}, await r.json())
        for path in ("/slow?ms=abc", "/slow?ms=-1", "/slow?ms=60001"):
            with self.subTest(path=path):
                self.assertEqual(400, (await self.client.get(path)).status)
        for path in ("/admin/health", "/admin/health?state=sideways", "/admin/delay", "/admin/delay?ms=x",
                     "/admin/delay?ms=-5", "/admin/delay?ms=60001"):
            with self.subTest(path=path):
                self.assertEqual(400, (await self.client.post(path)).status)

    async def test_admin_forbidden_through_lb(self):
        for path in ("/admin/health?state=down", "/admin/delay?ms=100"):
            with self.subTest(path=path):
                r = await self.client.post(path, headers={"X-Forwarded-For": "1.2.3.4"})
                self.assertEqual(403, r.status)
                self.assertEqual("P", r.headers["X-Served-By"])
        r = await self.client.get("/api/info")
        body = await r.json()
        self.assertTrue(body["healthy"])
        self.assertEqual(0, body["delayMs"])

    async def test_delay_applies_to_work_routes_not_health(self):
        r = await self.client.post("/admin/delay?ms=400")
        self.assertEqual({"id": "P", "delayMs": 400}, await r.json())
        t0 = time.monotonic()
        self.assertEqual(200, (await self.client.get("/health")).status)
        self.assertLess(time.monotonic() - t0, 0.3)
        for method, path in (("GET", "/api/info"), ("GET", "/api/headers"), ("POST", "/echo"), ("GET", "/")):
            with self.subTest(path=path):
                t0 = time.monotonic()
                r = await self.client.request(method, path)
                await r.read()
                self.assertGreaterEqual(time.monotonic() - t0, 0.38)
        r = await self.client.get("/api/info")
        self.assertEqual(400, (await r.json())["delayMs"])

    async def test_page_and_static(self):
        r = await self.client.get("/")
        html = await r.text()
        self.assertEqual(200, r.status)
        self.assertTrue(r.headers["Content-Type"].startswith("text/html"))
        self.assertIn("Served by P", html)
        self.assertIn("#455a64", html)
        self.assertNotIn("{{ID}}", html)
        self.assertNotIn("{{COLOR}}", html)
        self.assertIn("/static/live.js", html)

        r = await self.client.get("/static/live.js")
        self.assertEqual(200, r.status)
        self.assertIn("javascript", r.headers["Content-Type"])
        expected = (backend.PUBLIC_DIR / "live.js").read_bytes()
        self.assertEqual(expected, await r.read())

        self.assertEqual(404, (await self.client.get("/static/nope.css")).status)

    async def test_static_traversal_blocked(self):
        for path in (b"/static/../app.py", b"/static/../../pom.xml", b"/static/%2e%2e/index.html",
                     b"/static/..%2f..%2fpom.xml", b"/static/..\\..\\pom.xml"):
            with self.subTest(path=path):
                data = await raw_request(self.server.port,
                                         b"GET " + path + b" HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
                status = int(data.split(b" ", 2)[1])
                self.assertIn(status, (400, 403, 404))
                self.assertNotIn(b"<modelVersion>", data)
                self.assertNotIn(b"create_app", data)

    async def test_unknown_route_and_method(self):
        r = await self.client.get("/does-not-exist")
        self.assertEqual(404, r.status)
        r = await self.client.get("/echo")
        self.assertEqual(405, r.status)


METRIC_KEYS = ["id", "ts", "cpu", "cpuCores", "memUsedBytes", "memMaxBytes", "mem", "inFlight", "capacity",
               "requestCount", "uptimeSec"]


class MetricsTest(AioHTTPTestCase):
    async def get_application(self):
        return backend.create_app("P")

    async def test_metrics_fields_and_ranges(self):
        r = await self.client.get("/metrics", headers={"X-Forwarded-For": "10.0.0.1"})
        self.assertEqual(200, r.status)
        self.assertEqual("P", r.headers["X-Served-By"])
        m = await r.json()
        self.assertEqual(METRIC_KEYS, list(m.keys()))
        self.assertEqual("P", m["id"])
        self.assertTrue(m["cpu"] is None or 0 <= m["cpu"] <= 1)
        self.assertGreaterEqual(m["cpuCores"], 1)
        self.assertGreater(m["memUsedBytes"], 0)
        self.assertGreaterEqual(m["memMaxBytes"], m["memUsedBytes"])
        self.assertTrue(0 < m["mem"] <= 1)
        self.assertEqual(0, m["inFlight"])
        self.assertIsNone(m["capacity"])
        self.assertEqual(0, m["requestCount"])
        self.assertGreaterEqual(m["uptimeSec"], 0)
        await self.client.get("/api/info")
        self.assertEqual(1, (await (await self.client.get("/metrics")).json())["requestCount"])

    async def test_cpu_work_not_supported(self):
        self.assertEqual(404, (await self.client.post("/admin/cpu-work?ms=5")).status)


class MetricsCapacityTest(AioHTTPTestCase):
    async def get_application(self):
        return backend.create_app("Q", delay_ms=400, max_concurrent=1)

    async def test_capacity_and_in_flight_while_permit_busy(self):
        self.assertEqual(1, (await (await self.client.get("/metrics")).json())["capacity"])
        busy = [asyncio.ensure_future(self.client.get("/api/info")) for _ in range(2)]
        await asyncio.sleep(0.1)
        t0 = time.monotonic()
        r = await self.client.get("/metrics")
        self.assertEqual(200, r.status)
        self.assertLess(time.monotonic() - t0, 0.3)
        m = await r.json()
        self.assertGreaterEqual(m["inFlight"], 1)
        self.assertEqual(2, m["inFlight"])
        for f in busy:
            await f
        self.assertEqual(0, (await (await self.client.get("/metrics")).json())["inFlight"])


class BackendColorTest(AioHTTPTestCase):
    async def get_application(self):
        return backend.create_app("B")

    async def test_default_color_by_id(self):
        body = await (await self.client.get("/api/info")).json()
        self.assertEqual("#2e7d32", body["color"])
        html = await (await self.client.get("/")).text()
        self.assertIn("#2e7d32", html)


class MaxConcurrentTest(AioHTTPTestCase):
    async def get_application(self):
        return backend.create_app("Q", color="#123456", delay_ms=200, max_concurrent=1)

    async def test_requests_are_serialised_but_health_is_not(self):
        t0 = time.monotonic()
        rs = await asyncio.gather(self.client.get("/api/info"), self.client.get("/api/info"),
                                  self.client.get("/api/info"))
        self.assertTrue(all(r.status == 200 for r in rs))
        self.assertGreaterEqual(time.monotonic() - t0, 0.58)

        slow = asyncio.ensure_future(self.client.get("/api/info"))
        await asyncio.sleep(0.05)
        t0 = time.monotonic()
        self.assertEqual(200, (await self.client.get("/health")).status)
        self.assertLess(time.monotonic() - t0, 0.15)
        await slow


class LiveSocketTest(AioHTTPTestCase):
    async def get_application(self):
        return backend.create_app("P", color="#00838f")

    async def test_welcome_tick_echo(self):
        ws = await self.client.ws_connect("/ws/live")
        welcome = json.loads((await ws.receive(timeout=2)).data)
        self.assertEqual("welcome", welcome["type"])
        self.assertEqual("P", welcome["server"])
        self.assertEqual("#00838f", welcome["color"])
        self.assertTrue(welcome["sessionId"].startswith("s-"))
        self.assertEqual(1, welcome["clientsOnServer"])

        t0 = time.monotonic()
        tick = json.loads((await ws.receive(timeout=1.5)).data)
        self.assertLessEqual(time.monotonic() - t0, 1.2)
        self.assertEqual("tick", tick["type"])
        self.assertEqual("P", tick["server"])
        for k in ("ts", "uptimeSec", "clientsOnServer", "sessionAgeSec"):
            self.assertIn(k, tick)
        self.assertRegex(tick["ts"], r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}[+-]\d\d:\d\d$")

        info = await (await self.client.get("/api/info")).json()
        self.assertEqual(1, info["activeWsClients"])

        await ws.send_str(json.dumps({"type": "echo", "text": "hello"}))
        await ws.send_str("not json")
        while True:
            msg = json.loads((await ws.receive(timeout=2)).data)
            if msg["type"] == "echo":
                break
        self.assertEqual({"type": "echo", "server": "P", "text": "hello"}, msg)

        t0 = time.monotonic()
        ticks = 0
        while ticks < 2:
            if json.loads((await ws.receive(timeout=2)).data)["type"] == "tick":
                ticks += 1
        self.assertLess(time.monotonic() - t0, 2.3)
        await ws.close()


class ShutdownTest(unittest.IsolatedAsyncioTestCase):
    async def test_shutdown_closes_ws_with_1001(self):
        server = TestServer(backend.create_app("P"))
        client = TestClient(server)
        await client.start_server()
        try:
            ws = await client.ws_connect("/ws/live")
            self.assertEqual("welcome", json.loads((await ws.receive(timeout=2)).data)["type"])
            closer = asyncio.ensure_future(server.close())
            msg = await ws.receive(timeout=5)
            while msg.type == WSMsgType.TEXT:
                msg = await ws.receive(timeout=5)
            self.assertIn(msg.type, (WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.CLOSING))
            self.assertEqual(1001, ws.close_code)
            await closer
        finally:
            await client.close()


class CliTest(unittest.TestCase):
    def test_defaults(self):
        a = backend.parse_args(["--id", "A", "--port", "9001"])
        self.assertEqual("0.0.0.0", a.host)
        self.assertEqual("#1565c0", a.color)
        self.assertEqual(0, a.delay_ms)
        self.assertEqual(0, a.max_concurrent)

    def test_explicit(self):
        a = backend.parse_args(["--id", "P", "--port", "9005", "--host", "127.0.0.1", "--color", "#abcdef",
                                "--delay-ms", "10", "--max-concurrent", "8"])
        self.assertEqual(("P", 9005, "127.0.0.1", "#abcdef", 10, 8),
                         (a.id, a.port, a.host, a.color, a.delay_ms, a.max_concurrent))

    def test_invalid(self):
        for argv in ([], ["--id", "A"], ["--id", "A", "--port", "x"], ["--id", "A", "--port", "9001", "--max-concurrent", "-1"]):
            with self.subTest(argv=argv):
                with self.assertRaises(SystemExit):
                    import contextlib
                    import io
                    with contextlib.redirect_stderr(io.StringIO()):
                        backend.parse_args(argv)


if __name__ == "__main__":
    unittest.main()
