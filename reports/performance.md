# Performance report (NFR-01, NFR-02, NFR-03, NFR-04, throughput)

Date: 2026-12-08

## Environment

- OS: Microsoft Windows 11 Home Single Language 10.0.26200
- CPU: Intel Core i7-10750H @ 2.60 GHz (6 cores, 12 logical)
- RAM: 15.8 GB
- Everything (3 backends, LB, loadgen) runs on the same machine over 127.0.0.1.

```
java version "21.0.12.1" 2026-08-18 LTS
Java(TM) SE Runtime Environment (build 21.0.12.1+1-LTS-4)
Java HotSpot(TM) 64-Bit Server VM (build 21.0.12.1+1-LTS-4, mixed mode, sharing)
```

## Configuration

- LB: `config/lb-demo.json` unchanged (ROUND_ROBIN, 3 backends A/B/C on 9001-9003, healthCheck interval 2000 ms, timeout 1000 ms, healthyThreshold 2, unhealthyThreshold 2, snapshotIntervalMs 500, retry maxAttempts 3, rate limit exempts loopback).
- Backends: NFR-02/03/04 with `--max-concurrent 0` and delay 0; throughput with `--max-concurrent 8` and delay 50 ms.
- Ports 8080, 8081, 9001-9003 were free before the run and are free after it.

## Commands

```
java -jar backend/target/backend.jar --id A --port 9001 --max-concurrent 0     (same for B 9002, C 9003)
java -jar balancer/target/balancer.jar --config config/lb-demo.json
```

NFR-02 (1 warm-up run of 1000 requests discarded for each target, then the measured run):
```
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:9001/api/info --requests 5000 --concurrency 50
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:8080/api/info --requests 5000 --concurrency 50
```

NFR-03: poll `curl http://127.0.0.1:8081/api/snapshot` (done with Invoke-RestMethod, every ~50 ms plus request time, well under 100 ms). Backend B was killed (`Stop-Process -Force` on the java PID of port 9002), time until `status=DOWN` was measured, then B was restarted with `java -jar backend/target/backend.jar --id B --port 9002 --max-concurrent 0` and time until `status=UP` was measured. 3 rounds.

NFR-04 (DEMO step 6):
```
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:8080/api/info --duration-s 30 --concurrency 10
```
B killed at 10.0 s, restarted at 20.1 s.

Throughput (DEMO step 10):
```
curl -X POST "http://127.0.0.1:9001/admin/delay?ms=50"    (also 9002, 9003)
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:9001/api/info --requests 2000 --concurrency 48
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:8080/api/info --requests 2000 --concurrency 48
```

## Key numbers

NFR-02 final lines:
```
direct: Requests: 5000  ok: 5000  failed: 0  duration: 0.99 s  throughput: 5042.7 req/s
        Latency ms: p50=7.2  p95=16.2  p99=46.3  max=187.9
LB:     Requests: 5000  ok: 5000  failed: 0  duration: 2.74 s  throughput: 1821.7 req/s
        Latency ms: p50=23.9  p95=56.5  p99=90.0  max=217.0
```

NFR-03:

| Round | DOWN (s) | UP (s) |
|-------|----------|--------|
| 1 | 2.85 | 3.97 |
| 2 | 2.82 | 4.00 |
| 3 | 2.74 | 4.02 |

NFR-04 final line (the 1 failure is a 502 at the moment B was killed):
```
Requests: 142505  ok: 142504  failed: 1  duration: 30.00 s  throughput: 4749.7 req/s
Status:     200=142504 502=1
Served by:  A=60595 (42.5%) B=21313 (15.0%) C=60596 (42.5%)
Latency ms: p50=1.8  p95=4.0  p99=7.0  max=157.3
```

Throughput (max-concurrent 8, delay 50 ms):
```
direct: Requests: 2000  ok: 2000  failed: 0  duration: 14.78 s  throughput: 135.3 req/s
LB:     Requests: 2000  ok: 2000  failed: 0  duration: 4.97 s  throughput: 402.2 req/s
```

## Summary

| NFR | Target | Measured | Result |
|-----|--------|----------|--------|
| NFR-01 | >= 1000 concurrent client connections and 500 WebSocket tunnels without errors | 500/500 WS connected (A=166 B=167 C=167, reconnects 0, connectFailures 0) for 90 s while 20000 HTTP requests ran at concurrency 1000 (failed: 0, 200=20000); LB activeConnections peaked at 1500; `/api/snapshot` and GET via 8080 answered in 51/51 probes during (11 while HTTP load ran) and 5/5 after (see "NFR-01 (T-003)") | PASS |
| NFR-02 | LB p50 overhead <= 5 ms | Re-measured with `backendPool.enabled=true` (T-041, `DYNAMIC_WEIGHTED_SCORING`, 3 runs): difference 5.8 / 4.3 / 3.0 ms, mean 4.4 ms (p50 direct 6.0 / 6.1 / 5.3 ms, via LB 11.8 / 10.4 / 8.3 ms); same session with pool off: 8.2 / 7.2 / 5.0 ms, mean 6.8 ms; earlier (T-023, pool off): 10.2 / 9.1 / 6.4 ms; first measurement 16.7 ms | PASS on the mean (4.4 ms); run 1 is 5.8 ms, marginal (see "NFR-02 with connection pooling (v2)") |
| NFR-03 | DOWN and UP detected <= 5 s | DOWN 2.85 / 2.82 / 2.74 s; UP 3.97 / 4.00 / 4.02 s | PASS |
| NFR-04 | failed: 0 during backend kill/restart | Re-measured after T-021/T-022 (3 runs): failed: 0 of 180262 / 175701 / 182948; first measurement failed: 1 (502=1) of 142505 | PASS |
| Throughput (reference only) | ~3x | 135.3 req/s direct, 402.2 req/s via LB, ratio 2.97x | informative (about 3x) |

## Open issues

Status after the re-measurement (see "Re-measurement after fixes" at the end):
- NFR-02: still FAIL. Difference 16.7 ms -> 10.2 / 9.1 / 6.4 ms in the 3 re-measured runs (target 5 ms); improved by T-022 but not fixed.
- NFR-04: fixed. failed: 1 (502=1) -> failed: 0 in 3 of 3 runs; 33 requests over the 3 runs were retried on another backend (`attempts=2` in the access log) and answered 200.

First measurement (kept for comparison):

- NFR-02 FAIL (16.7 ms over a 5 ms target). Suspected cause: at concurrency 50 with unlimited backends the LB is the bottleneck (1822 req/s vs 5043 req/s direct), so p50 is dominated by queueing (50 / 1822 req/s is about 27 ms) rather than by per-request overhead. LB, backends and loadgen share one 6-core machine, which also adds CPU contention. A lower-concurrency run would be needed to isolate the pure proxy overhead; not done because the card fixes concurrency 50.
- NFR-04 FAIL (1 failed request). Suspected cause: the backend process was killed hard while a request was in flight on it; the LB returned 502 for that request instead of retrying on another backend (the response was not an empty-response retry case or the retry did not apply). After this, B was skipped and requests went to A and C with no further failures, and B rejoined after restart. This looks like a retry gap in the LB for in-flight requests on a killed backend; production code was not changed.
- The NFR-04 run sent 142505 requests, above the 20k per-run guideline (D-006), because the card requires `--duration-s 30`. Loadgen reuses keep-alive connections, so TIME_WAIT was not a problem.
- Earlier attempts in this session were discarded because they measured wrongly (Get-NetTCPConnection took seconds, so the kill came late; and the java launcher PID differs from the listening PID). The reported numbers come from the final run with PIDs resolved before timing.

## NFR-02 investigation (T-022)

Same machine and procedure as above: `config/lb-demo.json` unchanged, A/B/C with `--max-concurrent 0` and delay 0, one warm-up run of 1000 requests per target discarded, then `loadgen http --requests 5000 --concurrency 50` on `/api/info` directly (9001) and via the LB (8080). LB stdout/stderr were redirected to a file (console handler output goes there). Per-process CPU time was read from `Get-Process` (TotalProcessorTime / PrivilegedProcessorTime) before and after each measured run. The LB results vary by +-3 ms between runs, so several runs are shown.

### Profiling commands

```
java -Djdk.tracePinnedThreads=full -XX:StartFlightRecording=name=lb,settings=profile -jar balancer/target/balancer.jar --config config/lb-demo.json
java -Djdk.tracePinnedThreads=full -XX:StartFlightRecording=name=lb,settings=profile,jdk.SocketRead#enabled=false,jdk.SocketWrite#enabled=false,jdk.ExecutionSample#period=1ms,jdk.ThreadCPULoad#period=500ms -jar balancer/target/balancer.jar --config config/lb-demo.json
jcmd <lb-pid> JFR.dump name=lb filename=lb.jfr
jfr summary lb.jfr ; jfr view hot-methods lb.jfr ; jfr view native-methods lb.jfr ; jfr view gc lb.jfr
jfr view allocation-by-site lb.jfr ; jfr view contention-by-site lb.jfr
jfr print --stack-depth 30 --events jdk.NativeMethodSample,jdk.ThreadCPULoad lb.jfr
jstack <lb-pid>
```
Diagnostic only (temporary config outside the repo, not used for the conclusions): a copy of `lb-demo.json` with `logging.accessLog=false`.

### Largest costs measured (baseline, before changes)

- LB CPU: 8.6-10.4 s per 5000 requests (1.7-2.1 ms CPU per request), of which 4.2-4.6 s kernel. Backends 3.5-5.2 s (vs 0.9-2.0 s for the direct run, because every proxied request opens a new backend connection, D-006). Loadgen 9.5-11.7 s. On a 6-core/12-thread laptop this is about 10 busy logical CPUs during the LB run: the machine is saturated.
- Access log (synchronous `java.util.logging`): every request called `ConsoleHandler.publish` and `FileHandler.publish`, both `synchronized` and flushing per record, on the virtual thread. Native samples on the request path: `FileOutputStream.writeBytes` under `ConsoleHandler.publish` (12-16 samples, the largest data-path native after `connect0`). Disabling the access log (diagnostic config): p50 via LB 21-24 ms -> 14.6 / 15.4 ms, LB CPU 10.4 s -> 6.6 s.
- `HttpHeadReader.readHeadBytes` calls `in.available()` before every head byte; `java.io.BufferedInputStream.available()` always asks the socket (`Net.available` ioctl + socket lock), i.e. ~300 syscalls per request (request head from client + response head from backend). Seen as `sun.nio.ch.Net.available` native samples under `readHeadBytes`.
- New backend connection per request: `Net.connect0` 14-19 native samples (largest data-path native), and the kernel share of LB CPU (3.2-4.6 s per run).
- JIT: per-thread CPU (jdk.ThreadCPULoad) during the measured run shows C2/C1 compiler threads using about as much CPU as the virtual-thread carriers (e.g. 26.5% vs 23.3% of the machine); one 1000-request warm-up is not enough for the LB to reach steady state (LB CPU per run falls 8.8 s -> 6.3 s -> 3.8 s over three consecutive runs).
- Not significant: GC (4 young GCs, pauses 2.5-7 ms over the whole run), monitor contention (`contention-by-site`: only one class-loading entry), DNS (backend hosts are IP literals; no `lookupAllHostAddr` samples; the only `getHostByAddr` samples came from JFR's own SocketRead event instrumentation, so later recordings disable socket events), TCP_NODELAY (already set on client and backend sockets by LB and backend), backend selection (lock-free).
- `-Djdk.tracePinnedThreads=full`: no pinned stack printed in any run (JDK 21 reports only parking while pinned; the JUL handler monitors held during console/file writes blocked carriers without being reported).

### Changes and results

| # | Change | p50 direct (ms) | p50 via LB (ms) | difference (ms) | LB req/s |
|---|--------|-----------------|-----------------|-----------------|----------|
| 0 | baseline (run 1 / run 2) | 6.6 / 5.9 | 23.3 / 20.9 | 16.7 / 15.0 | 1805 / 2077 |
| 1 | access log written by one background thread (`AccessLog.AsyncWriter`, FIFO, bounded queue that blocks instead of dropping, drained in the shutdown hook) | 6.6 / 6.1 | 17.6 / 19.1 | 11.0 / 13.0 | 2182 / 2095 |
| 2 | + `SocketBufferedInputStream` for client and backend sockets: `available()` answered from the buffer, unsynchronized (no monitor around socket reads) | 6.2 / 5.5 | 16.6 / 15.3 | 10.4 / 9.8 | 2263 / 2667 |
| 3 | + lock-free `RpsMeter` (CAS on packed second/count) and `LatencyEwma` (CAS on double bits) | 6.1 / 5.6 | 16.6 / 16.8 | 10.5 / 11.2 | 2428 / 2289 |
| 4 | + log formatter without `String.format` (final code; runs 1 / 2 / 3) | 6.5 / 5.8 / 5.3 | 16.4 / 15.5 / 12.7 | 9.9 / 9.7 / 7.4 | 2306 / 2518 / 3168 |

Change 3 is within run-to-run noise (it removes a global monitor from every request, not a measurable latency win here). Row 4 is the final measurement, made with `-Djdk.tracePinnedThreads=full`: no pinned stack printed (0 lines matching `pinned` in LB stdout/stderr).

Access log check (final run): after each measured loadgen run of 5000 requests, the new access lines were `logs/lb.0.log` 5000 and console 5000 (all three runs), counted as lines matching `INFO access ... rid=` appended after the run started.

### Remaining difference (target not met: about 7-10 ms > 5 ms)

The target stays at 5 ms. After the changes the remaining gap is not LB code waiting on a lock or a log write; the evidence points to:

1. One machine is saturated. Final run 1 CPU: LB 7.6 s (3.5 s kernel), backends 6.4 s, loadgen 9.7 s for a run of ~2.2 s wall (loadgen alone uses about 9 s CPU even for the 0.9 s direct run). LB, backends and loadgen compete for 6 physical cores, so queueing in the closed loop of 50 clients dominates p50 (50 / 2306 req/s = 21.7 ms mean cycle).
2. A new TCP connection to the backend per request (D-006, pooling is T-017/T-018): backend CPU per request rises from ~0.2 ms (direct, keep-alive) to ~0.5-1.3 ms via the LB, plus the LB's kernel time of ~0.7 ms per request for connect/close.
3. JIT warm-up of the LB in the measured window: LB CPU per 5000 requests falls from 7.6-8.0 s (runs 1-2) to 3.8 s (run 3), and the difference falls with it (9.9 -> 7.4 ms).
4. LB-internal time per request from the access log (`ms=` field, head parsed to response flushed, includes the backend round trip): p50 8 ms, p90 18 ms during an LB run, while the backend itself answers in ~6 ms p50 at the same concurrency directly.

## Re-measurement after fixes (T-023)

- Date: 2026-12-08 (NFR-02 17:49-17:55, NFR-04 17:56-18:02)
- Commit: `64eb62f` (`git rev-parse --short HEAD`), after T-021 (retry when the backend resets) and T-022 (LB overhead)
- Same machine and environment as above; fat jars rebuilt with `mvnw.cmd package -DskipTests`; `config/lb-demo.json` unchanged; real processes on 127.0.0.1; ports 8080, 8081, 9001-9003 free before the start and after the end. At least 60 s pause between load blocks (TIME_WAIT on Windows).

```
java version "21.0.12.1" 2026-08-18 LTS
Java(TM) SE Runtime Environment (build 21.0.12.1+1-LTS-4)
Java HotSpot(TM) 64-Bit Server VM (build 21.0.12.1+1-LTS-4, mixed mode, sharing)
```

Processes (started once per NFR, LB stdout/stderr redirected to a file):
```
java -jar backend/target/backend.jar --id A --port 9001 --max-concurrent 0     (same for B 9002, C 9003; delay 0)
java -jar balancer/target/balancer.jar --config config/lb-demo.json
```

### NFR-02

Each run: one warm-up of 1000 requests per target (discarded), then the measured run; 60 s pause between the direct block and the LB block and between runs.
```
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:9001/api/info --requests 1000 --concurrency 50   (warm-up, discarded)
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:9001/api/info --requests 5000 --concurrency 50
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:8080/api/info --requests 1000 --concurrency 50   (warm-up, discarded)
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:8080/api/info --requests 5000 --concurrency 50
```

| Run | p50 direct (ms) | p50 via LB (ms) | difference (ms) | req/s direct | req/s via LB | <= 5 ms |
|-----|-----------------|-----------------|-----------------|--------------|--------------|---------|
| 1 | 7.3 | 17.5 | 10.2 | 4747.1 | 2360.0 | no |
| 2 | 4.9 | 14.0 | 9.1 | 6802.9 | 2815.3 | no |
| 3 | 5.2 | 11.6 | 6.4 | 6579.5 | 3277.1 | no |

All 6 measured runs: `ok: 5000  failed: 0`, `Status: 200=5000`. Final lines:
```
run 1 direct: Requests: 5000  ok: 5000  failed: 0  duration: 1.05 s  throughput: 4747.1 req/s
              Latency ms: p50=7.3  p95=19.2  p99=68.4  max=150.1
run 1 LB:     Requests: 5000  ok: 5000  failed: 0  duration: 2.12 s  throughput: 2360.0 req/s
              Latency ms: p50=17.5  p95=38.7  p99=97.0  max=194.6
run 2 direct: Requests: 5000  ok: 5000  failed: 0  duration: 0.73 s  throughput: 6802.9 req/s
              Latency ms: p50=4.9  p95=12.1  p99=36.8  max=146.7
run 2 LB:     Requests: 5000  ok: 5000  failed: 0  duration: 1.78 s  throughput: 2815.3 req/s
              Latency ms: p50=14.0  p95=36.2  p99=87.0  max=143.5
run 3 direct: Requests: 5000  ok: 5000  failed: 0  duration: 0.76 s  throughput: 6579.5 req/s
              Latency ms: p50=5.2  p95=11.8  p99=25.1  max=139.4
run 3 LB:     Requests: 5000  ok: 5000  failed: 0  duration: 1.53 s  throughput: 3277.1 req/s
              Latency ms: p50=11.6  p95=26.0  p99=114.8  max=192.5
```

Result: FAIL (difference > 5 ms in all 3 runs). Better than the first measurement (16.7 ms) and in the range of the T-022 final runs (9.9 / 9.7 / 7.4 ms). Suspected cause, unchanged from the T-022 analysis: the machine is saturated by LB + 3 backends + loadgen at concurrency 50, a new backend TCP connection per request (D-006; about 6100 sockets in TIME_WAIT after each LB block), and LB JIT warm-up (the difference shrinks run by run: 10.2 -> 9.1 -> 6.4 ms while LB req/s rises 2360 -> 3277). Production code was not changed.

### NFR-04

Per run: wait until A, B, C are UP in `/api/snapshot`, resolve the PID of the java process listening on 9002 before starting, start loadgen, `Stop-Process -Id <pid> -Force` at ~10 s, restart B at ~20 s (`java -jar backend/target/backend.jar --id B --port 9002 --max-concurrent 0`), wait for loadgen to exit. Times are measured from the loadgen launch. 60 s pause between runs.
```
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:8080/api/info --duration-s 30 --concurrency 10
```

| Run | B killed at (s) | B restarted at (s) | Requests | ok | failed | Status |
|-----|-----------------|--------------------|----------|----|--------|--------|
| 1 | 10.1 | 20.0 | 180262 | 180262 | 0 | 200=180262 |
| 2 | 10.0 | 20.1 | 175701 | 175701 | 0 | 200=175701 |
| 3 | 10.0 | 20.0 | 182948 | 182948 | 0 | 200=182948 |

Final lines:
```
run 1: Requests: 180262  ok: 180262  failed: 0  duration: 30.00 s  throughput: 6008.5 req/s
       Status:     200=180262
       Served by:  A=76134 (42.2%) B=27995 (15.5%) C=76133 (42.2%)
       Latency ms: p50=1.3  p95=3.2  p99=6.9  max=123.0
run 2: Requests: 175701  ok: 175701  failed: 0  duration: 30.00 s  throughput: 5856.4 req/s
       Status:     200=175701
       Served by:  A=72955 (41.5%) B=29792 (17.0%) C=72954 (41.5%)
       Latency ms: p50=1.5  p95=2.9  p99=5.9  max=113.4
run 3: Requests: 182948  ok: 182948  failed: 0  duration: 30.00 s  throughput: 6097.9 req/s
       Status:     200=182948
       Served by:  A=75348 (41.2%) B=32251 (17.6%) C=75349 (41.2%)
       Latency ms: p50=1.4  p95=2.6  p99=4.8  max=109.5
```

Result: PASS (failed: 0 in all 3 runs). The LB access log over the 3 runs has 33 requests with `attempts=2` (retried on A or C after B was killed, all status 200) and no non-200 status. As in the first measurement, each run sent far more than 20k requests because the card fixes `--duration-s 30`; about 45-47k sockets were in TIME_WAIT at the end of a run, with no failures.

## NFR-01 (T-003)

Target (PROJECT_SPEC §7): >= 1000 concurrent client connections and 500 WebSocket tunnels without errors.

- Date: 2026-12-08 (18:06-18:08), commit `01be027`; fat jars rebuilt with `mvnw.cmd package -DskipTests` before the run.
- Same machine and environment as above. Real processes on 127.0.0.1. Ports 8080, 8081, 9001-9003 free before the start and after the end; the previous load (T-023) ended about 4 minutes earlier (13 sockets in TIME_WAIT at the start).
- LB config: `config/lb.json` unchanged (ROUND_ROBIN, `rateLimit.exemptLoopback: true`, which also exempts loopback from `limits.maxConnectionsPerIp` = 100; `maxConnectionsTotal` = 10000).

Processes and load:
```
java -jar backend/target/backend.jar --id A --port 9001 --max-concurrent 0     (same for B 9002, C 9003; delay 0)
java -jar balancer/target/balancer.jar --config config/lb.json
java -jar loadgen/target/loadgen.jar ws --url ws://127.0.0.1:8080/ws/live --clients 500 --duration-s 90
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:8080/api/info --requests 20000 --concurrency 1000
```
Sequence: wait until A, B, C are UP in `/api/snapshot`; start the WS loadgen; once it reports `connected=500` (at t=1 s) start the HTTP loadgen, so both run at the same time (HTTP ran 7.6 s inside the 90 s WS window). Probes with `curl.exe --max-time 5` every ~0.5 s while HTTP ran and every ~2 s until the WS loadgen ended, then 5 probes after both ended: `GET http://127.0.0.1:8081/api/snapshot` and `GET http://127.0.0.1:8080/api/info`.

WS loadgen, first and last lines (all 90 per-second lines are identical apart from `t=`):
```
Opening 500 WebSocket clients to ws://127.0.0.1:8080/ws/live
t=1s connected=500 A=166 B=167 C=167 reconnects=0
...
t=89s connected=500 A=166 B=167 C=167 reconnects=0
t=90s connected=500 A=166 B=167 C=167 reconnects=0
```
WS: 500 / 500 connected from t=1 s to the end (A=166, B=167, C=167), reconnects 0, connectFailures 0 (the field is not printed when 0). `connected=500` also held during and right after the HTTP load.

HTTP loadgen output:
```
Sending 20000 requests with concurrency 1000 to http://127.0.0.1:8080/api/info
Requests: 20000  ok: 20000  failed: 0  duration: 7.62 s  throughput: 2624.0 req/s
Status:     200=20000
Served by:  A=6667 (33.3%) B=6668 (33.3%) C=6665 (33.3%)
Latency ms: p50=302.2  p95=853.5  p99=1373.6  max=2285.7
```
HTTP: 20000 requests, failed 0, status 200=20000. Both loadgens wrote nothing to stderr.

LB responsiveness (snapshot `totals` and per-backend `activeTunnels` from the probes):

| Phase | `/api/snapshot` answered | GET via 8080 answered (200) | Notes |
|-------|--------------------------|-----------------------------|-------|
| during HTTP + WS load | 11 / 11 | 11 / 11 (max 0.21 s) | `activeConnections` 1500 (1000 HTTP + 500 WS), `activeTunnels` 500 (A 166, B 167, C 167) |
| during WS load only | 40 / 40 | 40 / 40 | `activeConnections` 500, `activeTunnels` 500 |
| after both ended | 5 / 5 | 5 / 5 (1-24 ms) | `activeConnections` 0, `activeTunnels` 0, all backends UP, `status4xx` 0, `status5xx` 0 |

The LB log (stdout/stderr) has no WARN/SEVERE line and no exception for the run. About 18800 sockets were in TIME_WAIT right after the run (new backend connection per request, D-006); no failures came from it.

Result: PASS. 0 errors in both loadgens, 500 / 500 WS clients connected with no reconnect, and the LB (proxy and admin) kept answering during and after the load. No errors, so no component is suspected. The high HTTP latency (p50 302 ms) is queueing of 1000 concurrent clients on one saturated 6-core machine, not a failure; NFR-01 has no latency target. Production code was not changed; all started processes were stopped.

## NFR-02 with connection pooling (v2)

- Date: 2026-12-12 (10:25-10:45 local time)
- Machine: same as above (Windows 11, Intel Core i7-10750H, 6 cores / 12 logical, 15.8 GB RAM, Java 21.0.12.1); LB, 3 backends and loadgen on one machine over 127.0.0.1.
- Commit: `3c50323` (fat jars already built, not rebuilt). Ports 8080, 8081, 9001-9003 free before and after.
- Config: temporary copies of `config/lb-demo.json` outside the repo, identical except `"backendPool": { "enabled": true }` or `false`. Algorithm in both: `DYNAMIC_WEIGHTED_SCORING` (the current `lb-demo.json`, selection P2C, metrics polling on); rate limit exempts loopback.
- Backends: `java -jar backend/target/backend.jar --id A|B|C --port 9001|9002|9003 --max-concurrent 0` (delay 0), started once and shared by the two phases.
- Procedure: pool-on phase first, then pool-off phase in the same session (LB restarted with the other config). Per target (A direct, then via LB): 1 warm-up of 1000 requests (discarded), then 3 measured runs with a 30 s pause before each (TIME_WAIT).

```
java -jar balancer/target/balancer.jar --config <scratchpad>/lb-pool-true.json      (then lb-pool-false.json)
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:9001/api/info --requests 1000 --concurrency 50   (warm-up, discarded)
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:9001/api/info --requests 5000 --concurrency 50   (x3)
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:8080/api/info --requests 1000 --concurrency 50   (warm-up, discarded)
java -jar loadgen/target/loadgen.jar http --url http://127.0.0.1:8080/api/info --requests 5000 --concurrency 50   (x3)
```

| Pool | Run | p50 direct (ms) | p50 via LB (ms) | difference (ms) | req/s direct | req/s via LB | <= 5 ms |
|------|-----|-----------------|-----------------|-----------------|--------------|--------------|---------|
| on | 1 | 6.0 | 11.8 | 5.8 | 6078.4 | 3166.7 | no |
| on | 2 | 6.1 | 10.4 | 4.3 | 5859.5 | 3644.8 | yes |
| on | 3 | 5.3 | 8.3 | 3.0 | 6587.9 | 4348.1 | yes |
| on | mean | 5.8 | 10.2 | 4.4 | 6175.3 | 3719.9 | yes |
| off | 1 | 5.1 | 13.3 | 8.2 | 6895.3 | 2867.0 | no |
| off | 2 | 4.9 | 12.1 | 7.2 | 6822.5 | 3314.4 | no |
| off | 3 | 5.3 | 10.3 | 5.0 | 6740.2 | 3785.7 | yes (equal to 5.0) |
| off | mean | 5.1 | 11.9 | 6.8 | 6819.3 | 3322.4 | no |

All 12 measured runs: `ok: 5000  failed: 0`, `Status: 200=5000`. Difference = p50 via LB minus p50 direct, per run.

Result: PASS on the mean of the 3 runs with pooling on (4.4 ms <= 5 ms; the threshold was not relaxed), but not clean: run 1 is 5.8 ms (above 5 ms), runs 2 and 3 are 4.3 and 3.0 ms. With pooling off, the same session gives a mean of 6.8 ms (FAIL on the mean; 8.2 / 7.2 / 5.0 ms), so pooling lowers the mean p50 overhead by about 2.4 ms and raises LB throughput by about 12% (3720 vs 3322 req/s mean). Earlier (T-023, pool off, `ROUND_ROBIN`) differences were 10.2 / 9.1 / 6.4 ms.

Caveats: run-to-run noise on this shared machine is about +-3 ms (direct p50 alone varies 4.6-7.3 ms between sessions), and both phases improve from run 1 to run 3 (JIT warm-up of the LB: one 1000-request warm-up is not enough). Pool-on run 1 is above 5 ms for that reason. The result is therefore marginal; a pass on the mean should not be read as a guaranteed margin. An earlier attempt of the same session was discarded because the pool-off LB could not bind 8080 (the pool-on LB was still running after the launcher process was stopped), so its pool-off numbers were really pool-on; the table above comes from the repeated, verified run (the pool-off LB log shows no bind error). Production code and `config/` were not changed.
