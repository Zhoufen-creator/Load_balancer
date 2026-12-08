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
