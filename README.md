# LTM Load Balancer

A **Layer 7 (HTTP/1.1) load balancer written from scratch on Java sockets** — network programming course project (Lập trình mạng).

It sits in front of several backend servers, spreads HTTP requests and WebSocket connections across them with switchable algorithms, removes dead servers automatically, rate-limits abusive clients, and shows everything live on a WebSocket-powered dashboard.

> **Status:** documentation-first. Design is complete (see `docs/`); implementation follows these documents.

## Features

| Tier | Features |
|------|----------|
| **MVP** | HTTP/1.1 reverse proxy with keep-alive and per-request balancing · Round Robin, Smooth Weighted RR, Least Connections, IP Hash (rendezvous) — switchable live · active health checks with anti-flapping thresholds · transparent retry/failover · `X-Forwarded-*` headers · timeouts and limits (408/413/431/502/503/504) · real-time dashboard over WebSocket · demo backend app · load generator |
| **Ext 1** | WebSocket proxying (upgrade + byte tunnel) · clients auto-reconnect to live servers · per-IP token-bucket rate limiting (429) and connection caps · dashboard event feed |
| **Ext 2** *(optional)* | Drain mode · backend self-registration · sticky cookie · latency percentiles · backend connection pooling · path routing · non-Java backend |

## Architecture at a glance

```
            ┌────────────── Load balancer (one JVM) ──────────────┐
 Browser ──▶│ :8080 data plane                                    │──▶ Backend A :9001
 Phone   ──▶│   rate limit → strategy → HTTP relay / WS tunnel    │──▶ Backend B :9002
 loadgen ──▶│ health checker ── GET /health every 2 s ───────────▶│──▶ Backend C :9003
            │ :8081 admin plane ── dashboard + /ws/admin          │
            └─────────────────────────────────────────────────────┘
                              ▲ WebSocket (live stats, commands)
                          Dashboard
```

Details: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Tech stack

- **Java** — JDK 25 LTS recommended (JDK 21+ required); virtual threads, blocking socket I/O.
- **Networking:** JDK only (`java.net`, `java.io`, `java.util.concurrent`). HTTP parsing and the WebSocket protocol (RFC 6455) are implemented in this project.
- **Dependencies:** Gson (JSON), JUnit 5 (tests). Build: Maven multi-module.
- **Browser:** vanilla HTML/CSS/JS, no build step, no CDN (works offline).

## Prerequisites

- JDK 21+ (`java -version`), Maven 3.9+ (`mvn -v`).
- Optional for the demo: Wireshark (+ Npcap on Windows), a phone on the same network.

## Build & run

```bash
mvn -q package                       # builds fat jars in */target/

# one command: backends A, B, C + LB (demo profile)
scripts/start-demo.ps1               # Windows (PowerShell)
./scripts/start-demo.sh              # macOS / Linux
scripts/stop-demo.ps1 | ./scripts/stop-demo.sh
```

Manual start:

```bash
java -jar backend/target/backend.jar --id A --port 9001
java -jar backend/target/backend.jar --id B --port 9002
java -jar backend/target/backend.jar --id C --port 9003
java -jar balancer/target/balancer.jar --config config/lb.json
```

Then open:

| URL | What |
|-----|------|
| http://127.0.0.1:8081 | Dashboard (admin plane, localhost only by default) |
| http://127.0.0.1:8080 | Demo page through the load balancer |

Load generator:

```bash
java -jar loadgen/target/loadgen.jar http  --url http://127.0.0.1:8080/api/info --requests 1000 --concurrency 50
java -jar loadgen/target/loadgen.jar ws    --url ws://127.0.0.1:8080/ws/live --clients 30
java -jar loadgen/target/loadgen.jar flood --url http://<LAN-IP>:8080/api/info --rps 30 --duration-s 15
```

## Ports

| Port | Process |
|------|---------|
| 8080 | LB data plane |
| 8081 | LB admin plane (dashboard) |
| 9001–9003 | Backends A–C (9004 = D for scale-out demo) |

## Project structure

```
common/     shared HTTP parser, WebSocket codec, mini HTTP server
balancer/   the load balancer (proxy, strategies, health, limits, metrics, admin + dashboard)
backend/    demo backend app (+ demo page with auto-reconnect)
loadgen/    load generator CLI (http | ws | flood)
config/     lb.json, lb-demo.json
scripts/    start/stop scripts (PowerShell + sh)
docs/       documentation
```

## Documentation

| Doc | Contents |
|-----|----------|
| [PROJECT_SPEC.md](docs/PROJECT_SPEC.md) | Goals, scope tiers, requirements, constraints, acceptance criteria |
| [ARCHITECTURE.md](docs/ARCHITECTURE.md) | Components, request/WebSocket lifecycle, threading model, algorithms, health checks, rate limiting, failure handling |
| [DECISIONS.md](docs/DECISIONS.md) | Decision log with alternatives and rationale |
| [API.md](docs/API.md) | Data/admin plane behaviour, dashboard WebSocket protocol, backend API, config reference, loadgen CLI |
| [DEMO.md](docs/DEMO.md) | Step-by-step live demo script, fallbacks, Q&A preparation |
| [TESTING.md](docs/TESTING.md) | Unit, integration, performance and manual test plan |
