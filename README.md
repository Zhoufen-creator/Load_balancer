# LTM Load Balancer

A Layer 7 load balancer for the network programming course (*Lập trình mạng*). It routes HTTP/1.1 requests and WebSocket connections to multiple backends using Java sockets and virtual threads. The project implements HTTP parsing and WebSocket framing and uses Java's TLS support for optional HTTPS and WSS.

## Quick start with Docker

Run commands from the repository root with Docker Desktop or Docker Engine and the Compose plugin. Docker builds the Java services inside the image.

For a local demo, use the [local override](docker-compose.local.yml) to keep the app on loopback and avoid conflicts with IIS on port 8080. Your Compose version must support `!override`.

```sh
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d --build
```

1. Open the [dashboard](http://localhost:8081) and check that A, B and C are **UP**.
2. Open the [demo client](http://localhost:18880) or request [`/api/info`](http://localhost:18880/api/info) to see which backend replied.
3. In **Công cụ demo**, select **Hỗn hợp** and **Medium**, then click **Gửi 9 request**. Inspect **Điểm tải DWS** on the servers page. The Docker console can also slow down, stop and revive a backend.

If port 8080 is free, the default setup uses `docker compose up -d --build` and serves the [client on port 8080](http://localhost:8080). On Windows, `.\scripts\docker-demo.ps1 up` starts that default setup and opens the dashboard. Choose one setup at a time. Run `docker compose down` to stop the demo.

### HTTPS and WSS

On Windows, use PowerShell with a JDK 21+ installation that includes `java` and `keytool`. Generate the local certificate before enabling the [TLS override](docker-compose.tls.yml).

```powershell
.\scripts\demo-cert.ps1
docker compose -f docker-compose.yml -f docker-compose.local.yml -f docker-compose.tls.yml up -d --build
```

Open [https://localhost:18443](https://localhost:18443). The client selects `wss://` on HTTPS pages and `ws://` on HTTP pages. HTTP remains available on port 18880.

The script creates a 90-day self-signed certificate for `localhost`, `127.0.0.1` and `::1`, and reuses an existing identity. It leaves the Windows trust store unchanged. Browsers may show a warning or block WSS. The [Loadgen examples](#load-generator) use the public certificate directly. Keep the private key and password in the ignored `.tls/` directory.

## How routing works

```text
Browser / Loadgen
  HTTP, WS    :8080 ──┐
  HTTPS, WSS  :8443 ──┴─► Load balancer ── HTTP / WS ──► A :9001, B :9002, C :9003
                           │       └── /health and /metrics probes
Dashboard     :8081 ◄──────┘
```

The diagram shows listener ports inside the load balancer. TLS terminates there. Backend traffic, the dashboard and the Docker demo console use plain HTTP or WS.

- **Routing** supports Round Robin, Weighted Round Robin, Least Active Requests, IP Hash and Dynamic Weighted Scoring (DWS, default). Switch algorithms from the dashboard while traffic is running.
- **DWS** scores CPU (35%), JVM heap (15%), active requests and tunnels (30%) and latency (20%). Lower scores are preferred. The score table shows stale inputs. DWS renormalizes the remaining weights and falls back to active load when needed.
- **Selection** defaults to P2C, which compares two random candidates. BEST scores all eligible candidates. Change the strategy and weights in **Tinh chỉnh DWS**. Per-server weights apply to Weighted Round Robin.
- **Concurrency and failover** use atomic backend selection and reservation, health checks, draining, backend registration and retries for eligible requests. The demo client reconnects if a WebSocket tunnel closes.
- **Traffic controls** include connection caps, optional sticky cookies, backend connection pooling and per-IP rate limiting. Rate limiting starts disabled in [Docker](config/lb-docker.json) and enabled with a loopback exemption in the [local demo](config/lb-demo.json).

## Build and run without Docker

Use **JDK 21 or newer**. The Maven wrapper builds the backend, balancer and Loadgen JARs. Run the local build if you want to use Loadgen or the benchmark scripts from the host, even when the services run in Docker.

| Task | Windows PowerShell | macOS / Linux |
|---|---|---|
| Build JARs | `.\mvnw.cmd -q package -DskipTests` | `sh mvnw -q package -DskipTests` |
| Start local demo | `.\scripts\start-demo.ps1` | `bash scripts/start-demo.sh` |
| Stop local demo | `.\scripts\stop-demo.ps1` | `bash scripts/stop-demo.sh` |
| Unit and integration tests | `.\mvnw.cmd verify` | `sh mvnw verify` |

Build before starting the scripts. Stop the Docker stack first to free the shared ports. The scripts use `config/lb-demo.json`, port 8080 for the client and 8081 for the dashboard. The **Công cụ demo** drawer requires the Docker console.

For manual startup, run each command in a separate terminal. These commands use [lb.json](config/lb.json), which sets a 30-second backend read timeout. The Docker and local demo configurations use 5 seconds.

```sh
java -jar backend/target/backend.jar --id A --port 9001 --max-concurrent 8
java -jar backend/target/backend.jar --id B --port 9002 --max-concurrent 8
java -jar backend/target/backend.jar --id C --port 9003 --max-concurrent 8
java -jar balancer/target/balancer.jar --config config/lb.json
```

For the optional [Python backend](backend-py/), use Python 3 and run these commands in a virtual environment.

```sh
python -m pip install -r backend-py/requirements.txt
python -m unittest discover -s backend-py/tests -v
```

## Demo endpoints

Use the Java demo backends through the load balancer. The workload endpoints accept `mode=light`, `medium` (default) or `heavy`.

| Request | Purpose |
|---|---|
| `GET /api/info` | Identify the responding backend and request |
| `GET /api/prime?mode=heavy` | Count primes up to 4,500,000 to generate CPU work |
| `GET /api/image/resize?mode=medium` | Decode, resize and encode a sample JPEG, returning JSON metadata |
| `GET /api/image/resize?mode=medium&output=image` | Return the resized JPEG for display |
| `GET /api/sleep?mode=heavy` | Simulate a 500 ms wait |
| `WS /ws/live` | Observe the backend holding the live connection |

The [dashboard snapshot](http://localhost:8081/api/snapshot) includes backend scores, health, GC statistics, retries, timeouts and load balancer CPU and heap usage.

## Load generator

These commands use the local Docker override. Substitute `8080` for `18880` when using the default HTTP listener. Mixed traffic uses 40% info, 30% prime, 20% resize and 10% sleep. The seed controls the order of tasks.

```sh
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:18880/api/info --requests 2000 --concurrency 16
java -jar loadgen/target/loadgen.jar mixed --url http://127.0.0.1:18880 --requests 1000 --concurrency 16 --mode medium --seed 42
java -jar loadgen/target/loadgen.jar ws --url ws://127.0.0.1:18880/ws/live --clients 6 --duration-s 10
java -jar loadgen/target/loadgen.jar flood --url http://127.0.0.1:18880/api/info --rps 100 --duration-s 30
```

After enabling TLS, use the public certificate for HTTPS and WSS.

```sh
java -jar loadgen/target/loadgen.jar http --url https://localhost:18443/api/info --ca-cert .tls/server.pem --requests 100 --concurrency 4
java -jar loadgen/target/loadgen.jar ws --url wss://localhost:18443/ws/live --ca-cert .tls/server.pem --clients 6 --duration-s 10
```

To compare algorithms and display results on the dashboard's Experiments page, run this command in Bash.

```bash
java -jar loadgen/target/loadgen.jar experiment --url http://127.0.0.1:18880/api/info --admin ws://127.0.0.1:8081/ws/admin \
  --algorithms ROUND_ROBIN,LEAST_ACTIVE_REQUESTS,DYNAMIC_WEIGHTED_SCORING --requests 3000 --concurrency 16 --repeats 3
```

## Benchmarks

Use Python 3, the locally built Loadgen JAR and the Docker demo images. Run benchmarks separately from live demos. The scripts reconfigure containers and temporarily stop the demo console.

**S4–S6** compare CPU-heavy, image-resize and mixed workloads across nine routing variants, including DWS with individual inputs removed. The scripts apply the CPU, memory and monitoring overrides and disable Memory Guard for all variants.

```powershell
.\scripts\benchmark.ps1 -Mode Smoke
.\scripts\benchmark.ps1 -Mode Full
```

Smoke runs 27 trials. Full runs 135 trials by default with 15 seconds of warm-up and 60 seconds of load per trial. Use `.\scripts\benchmark.ps1 -Mode Full -Resume` after an interruption or `-Out reports/recheck` for a new run. Each mode writes `runs.csv` and `summary.csv` under `reports/stage2/` by default. The script restores the HTTP-only local Docker setup when it finishes.

**S10** compares HTTP and HTTPS for fresh connections and HTTP/1.1 keep-alive. Enable TLS first, then run `python -B scripts/benchmark-s10.py`. It writes `fresh.csv` and `keepalive.csv` to `reports/stage3/`. Use `--out reports/s10-recheck` to repeat the test in a fresh directory.

Open the [sample capture](reports/stage3/s10.pcap) in Wireshark. Compare `tcp.port == 8080` with `tcp.port == 8443` to inspect the HTTP exchange and TLS handshake inside Docker.

## Ports

| Service | Default host port | Local Docker override |
|---|---|---|
| HTTP / WS | 8080 | 18880 → 8080 |
| HTTPS / WSS | Disabled | 18443 → 8443 with the TLS override |
| Dashboard and admin API | 8081 | 8081 |
| Demo console API | 8090 in Docker | 8090 |
| Backends A, B, C | 9001–9003 | 9001–9003 |
| Optional backend D for scale-out | 9004 | Outside the default stack |
