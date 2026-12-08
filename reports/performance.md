# Performance report (NFR-02, NFR-03, NFR-04, throughput)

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
| NFR-02 | LB p50 overhead <= 5 ms | p50 direct 7.2 ms, p50 via LB 23.9 ms, difference 16.7 ms | FAIL |
| NFR-03 | DOWN and UP detected <= 5 s | DOWN 2.85 / 2.82 / 2.74 s; UP 3.97 / 4.00 / 4.02 s | PASS |
| NFR-04 | failed: 0 during backend kill/restart | failed: 1 (502=1) of 142505 | FAIL |
| Throughput (reference only) | ~3x | 135.3 req/s direct, 402.2 req/s via LB, ratio 2.97x | informative (about 3x) |

## Open issues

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
