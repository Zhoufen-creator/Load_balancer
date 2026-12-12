# LTM Load Balancer

A **Layer 7 (HTTP/1.1) load balancer written from scratch on Java sockets**, built for the network programming course (Lập trình mạng).

It sits in front of several backend servers and spreads HTTP requests and WebSocket connections across them. It switches algorithms live, takes dead servers out automatically, rate-limits abusive clients and shows everything on a live dashboard.

**Highlights**

- **Algorithms, switchable live:** Round Robin, Weighted Round Robin, Least Active Requests, IP Hash and **Dynamic Weighted Scoring** (default).
  - DWS scores each server from CPU, memory, in-flight requests and latency, then picks the lighter one with power-of-two-choices.
  - `loadgen experiment` and `loadgen recommend` compare the algorithms on the same load.
- **Health checks and failover:** active checks with anti-flapping thresholds, transparent retry on another server, drain mode, add/remove servers at runtime, backend self-registration.
- **WebSocket proxying:** clients reconnect to a live server when theirs dies. Also per-IP token-bucket rate limiting (429), connection caps, sticky cookie and backend connection pooling.
- **Dashboard** (http://127.0.0.1:8081, WebSocket-driven) with four pages:
  - **Overview:** totals, per-server share, traffic chart, event feed.
  - **Servers:** CPU / RAM / latency charts and per-server actions.
  - **Settings:** algorithm, rate limit, DWS weights.
  - **Experiments:** algorithm comparison results.
  - In the Docker setup, a **Demo tools** drawer generates load and injects faults: slow, failing health check, kill or revive a server.
- **JDK only** for networking: the HTTP parser and the WebSocket protocol (RFC 6455) are implemented in this project. Dependencies are Gson and JUnit 5.

```
            ┌────────────── Load balancer (one JVM) ──────────────┐
 Browser ──▶│ :8080 data plane                                    │──▶ Backend A :9001
 loadgen ──▶│   rate limit → strategy → HTTP relay / WS tunnel    │──▶ Backend B :9002
            │ health checker + metrics collector ────────────────▶│──▶ Backend C :9003
            │ :8081 admin plane ── dashboard + /ws/admin          │
            └─────────────────────────────────────────────────────┘
```

## Installation

**Required**

- **JDK 21 or newer** (JDK 25 LTS recommended). Check with `java -version`.
- Maven is **not** required: the repository ships the Maven wrapper (`mvnw` / `mvnw.cmd`).

**Optional**

- **Docker Desktop** for the one-command demo with the Demo tools drawer.
- **Python 3** (tested with 3.11) for the Python backend (`backend-py/`): `pip install -r backend-py/requirements.txt`.
- Wireshark (+ Npcap on Windows) and a phone on the same network, for the live network demo.

**Build**

```bash
./mvnw -q package -DskipTests          # Windows: .\mvnw.cmd -q package -DskipTests
```

This builds the fat jars `balancer/target/balancer.jar`, `backend/target/backend.jar` and `loadgen/target/loadgen.jar`.

## How to run

### Option 1: Docker (one command, recommended for the demo)

```bash
docker compose up -d --build
```

This starts the LB, backends A, B, C and the demo console. On Windows, `scripts\docker-demo.ps1 up` does the same and opens the browser.

| URL | What |
|-----|------|
| http://localhost:8081 | Dashboard. The **Công cụ demo** button opens the Demo tools drawer |
| http://localhost:8080 | Demo page served through the load balancer |

Stop with `docker compose down`.

### Option 2: Local scripts

```powershell
scripts\start-demo.ps1        # Windows: backends A, B, C + LB, each in its own window
scripts\stop-demo.ps1
```

```bash
./scripts/start-demo.sh       # macOS / Linux
./scripts/stop-demo.sh
```

Then open http://127.0.0.1:8081 (dashboard) and http://127.0.0.1:8080 (demo page). The Demo tools drawer needs the Docker setup; everything else works the same.

### Option 3: Manual start

```bash
java -jar backend/target/backend.jar --id A --port 9001
java -jar backend/target/backend.jar --id B --port 9002
java -jar backend/target/backend.jar --id C --port 9003
java -jar balancer/target/balancer.jar --config config/lb.json
```

The admin plane listens on localhost only. To expose it, set `admin.host` and `admin.token` in the config, then open `http://<host>:8081/?token=<token>`.

### Load generator

```bash
java -jar loadgen/target/loadgen.jar http  --url http://127.0.0.1:8080/api/info --requests 2000 --concurrency 16
java -jar loadgen/target/loadgen.jar ws    --url ws://127.0.0.1:8080/ws/live --clients 30
java -jar loadgen/target/loadgen.jar flood --url http://127.0.0.1:8080/api/info --rps 100 --duration-s 30

# compare algorithms; results appear on the dashboard's Experiments page
java -jar loadgen/target/loadgen.jar experiment --url http://127.0.0.1:8080/api/info --admin ws://127.0.0.1:8081/ws/admin \
  --algorithms ROUND_ROBIN,LEAST_ACTIVE_REQUESTS,DYNAMIC_WEIGHTED_SCORING --requests 3000 --concurrency 16 --repeats 3
```

### Tests

```bash
./mvnw verify                                       # unit + integration tests
python -m unittest discover -s backend-py/tests -v  # Python backend
```

### Ports

| Port | Process |
|------|---------|
| 8080 | LB data plane |
| 8081 | LB admin plane (dashboard) |
| 8090 | Demo console API (Docker only, localhost) |
| 9001–9003 | Backends A–C (9004 = D for the scale-out demo) |
