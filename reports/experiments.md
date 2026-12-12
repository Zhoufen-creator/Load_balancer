# Experiment report: comparing load-balancing algorithms

Plan: docs/EXPERIMENTS.md (§1 to §9). Raw data: `reports/experiments/20261212-0958/` (one CSV and one .md per scenario or S4 variant, plus `recommendation.md`). Run on 2026-12-12 with `scripts/run-experiments.ps1` (default settings, about 15 minutes).

## 1. Machine (EXPERIMENTS §2)

| Item | Value |
|------|-------|
| CPU | Intel Core i7-10750H @ 2.60 GHz, 6 cores |
| Logical cores | 12 |
| RAM | 15.8 GB |
| OS | Windows 11 Home Single Language 10.0.26200 |
| JDK | Java 21.0.12.1 LTS (HotSpot 64-Bit Server VM) |
| Power | AC power connected (battery status "charging/AC"), power plan Balanced |
| Layout | one laptop runs the LB, all three backends and `loadgen` |

## 2. Configuration

- LB: `config/lb-experiment.json` (backendPool and metrics enabled, default `scoring` values: weights cpu/mem/load/latency = 0.35/0.15/0.30/0.20, P2C, latencyRefMs 200, defaultCapacity 8).
- Backends restarted by `start-experiment.ps1` before S1, S2, S3 and the S4 block (S4 runs on S2). Backends are not restarted between algorithms of one scenario.
- S1: A, B, C all cpu 2 ms, delay 20 ms, max 8. S2: C is cpu 6 ms, delay 20 ms, max 4. S3: as S1, B delay becomes 200 ms at t = 10 s and is restored to 20 ms after each run.
- Load: concurrency 16, 3000 requests per run (S1, S2, S4) or 30 s per run (S3), 200 warm-up requests, 3 repeats, 5 s pause, algorithm order rotated per repeat.
- Every number below is mean ± sample standard deviation (n-1) over n = 3 repeats. A difference is called meaningful only if larger than twice the larger sd (EXPERIMENTS §7).

## 3. Results

Algorithm names: RR = ROUND_ROBIN, LAR = LEAST_ACTIVE_REQUESTS, DWS = DYNAMIC_WEIGHTED_SCORING. Errors were 0 in every run of every scenario.

### S1 homogeneous

| Algorithm | Throughput (req/s) | p50 (ms) | p95 (ms) | p99 (ms) | Errors | Share A / B / C |
|---|---|---|---|---|---|---|
| RR | 507.6 ± 0.8 | 31.4 ± 0.0 | 32.5 ± 0.2 | 34.3 ± 1.7 | 0 | 33.3% / 33.3% / 33.3% |
| LAR | 508.3 ± 1.0 | 31.4 ± 0.1 | 32.3 ± 0.1 | 33.3 ± 0.5 | 0 | 33.4% / 33.3% / 33.4% |
| DWS | 508.2 ± 1.8 | 31.4 ± 0.1 | 32.5 ± 0.2 | 33.4 ± 0.5 | 0 | 33.1% / 33.5% / 33.4% |

### S2 heterogeneous (C weaker)

| Algorithm | Throughput (req/s) | p50 (ms) | p95 (ms) | p99 (ms) | Errors | Share A / B / C |
|---|---|---|---|---|---|---|
| RR | 382.4 ± 0.9 | 31.7 ± 0.1 | 63.5 ± 0.2 | 64.3 ± 0.2 | 0 | 33.3% / 33.3% / 33.3% |
| LAR | 476.1 ± 1.2 | 31.4 ± 0.1 | 47.2 ± 0.3 | 53.2 ± 8.8 | 0 | 36.4% / 36.9% / 26.7% |
| DWS | 509.2 ± 0.4 | 31.4 ± 0.0 | 32.2 ± 0.0 | 33.0 ± 0.1 | 0 | 39.0% / 40.1% / 20.9% |

### S3 sudden slowdown (B delay 20 to 200 ms at t = 10 s)

| Algorithm | Throughput (req/s) | p50 (ms) | p95 (ms) | p99 (ms) | Errors | Share A / B / C |
|---|---|---|---|---|---|---|
| RR | 246.3 ± 0.4 | 31.4 ± 0.0 | 367.8 ± 8.6 | 401.5 ± 9.3 | 0 | 33.3% / 33.3% / 33.3% |
| LAR | 408.9 ± 1.1 | 31.3 ± 0.0 | 33.0 ± 0.0 | 218.3 ± 0.1 | 0 | 41.0% / 18.0% / 40.9% |
| DWS | 448.9 ± 0.9 | 31.3 ± 0.0 | 32.5 ± 0.0 | 217.5 ± 0.1 | 0 | 42.7% / 14.7% / 42.6% |

### S4 DWS sensitivity (on S2, algorithm DWS, n = 3 each)

| Label | Weights (cpu, mem, load, latency) | Selection | Throughput (req/s) | p50 (ms) | p95 (ms) | p99 (ms) | Errors | Share A / B / C |
|---|---|---|---|---|---|---|---|---|
| V0-baseline | 0.35, 0.15, 0.30, 0.20 | P2C | 502.9 ± 8.4 | 31.4 ± 0.1 | 35.6 ± 5.8 | 40.1 ± 12.1 | 0 | 39.3% / 39.7% / 21.0% |
| V1-best | 0.35, 0.15, 0.30, 0.20 | BEST | 506.8 ± 2.7 | 31.4 ± 0.1 | 32.3 ± 0.1 | 36.7 ± 6.8 | 0 | 40.3% / 39.8% / 19.8% |
| V2-no-mem | 0.41, 0, 0.35, 0.24 | P2C | 508.6 ± 0.4 | 31.3 ± 0.1 | 32.2 ± 0.1 | 33.1 ± 0.6 | 0 | 39.9% / 39.5% / 20.5% |
| V3-cpu-only | 1, 0, 0, 0 | P2C | 299.8 ± 34.5 | 32.3 ± 0.3 | 115.0 ± 17.7 | 126.2 ± 0.7 | 0 | 37.6% / 38.8% / 23.6% |
| V4-load-only | 0, 0, 1, 0 | P2C | 507.8 ± 2.2 | 31.3 ± 0.1 | 32.2 ± 0.1 | 36.9 ± 7.2 | 0 | 38.3% / 38.0% / 23.7% |
| V5-latency-only | 0, 0, 0, 1 | P2C | 428.7 ± 1.2 | 31.6 ± 0.1 | 63.2 ± 0.0 | 64.0 ± 0.1 | 0 | 49.8% / 50.2% / 0% |

References from S2: RR p95 63.5 ± 0.2, LAR p95 47.2 ± 0.3.

## 4. Hypotheses

- **H1 (S1: all about equal): supported.** p95 is 32.5 / 32.3 / 32.5 ms and throughput 507.6 to 508.3 req/s for RR / LAR / DWS. All differences are far below twice the sd.
- **H2 (S2: LAR and DWS beat RR on p95): supported.** RR 63.5 ms, LAR 47.2 ms (-16.3 ms, meaningful), DWS 32.2 ms (-31.3 ms, meaningful). C's share drops from 33.3% (RR) to 26.7% (LAR) and 20.9% (DWS). DWS is also meaningfully better than LAR (-15.0 ms).
- **H3 (S3: LAR and DWS adapt, RR keeps sending a third to the slow backend): supported for the aggregate numbers.** RR p95 367.8 ms with B at 33.3%; LAR 33.0 ms (B 18.0%) and DWS 32.5 ms (B 14.7%). Both adaptive algorithms still show p99 of about 218 ms, which is the short window after the slowdown before traffic moves away. The time to adapt was not measured per second, so "within seconds" is only indirectly supported (p95 stays at baseline, so the window is under 5% of requests).
- **H4 (S4): partly supported, partly failed.**
  - P2C better than BEST (herding): **not supported.** V0 (P2C) p95 35.6 ± 5.8 ms vs V1 (BEST) 32.3 ± 0.1 ms. The difference is not meaningful (3.3 ms < 2 × 5.8), and the V0 mean is raised by one slower first repeat (42.3 ms, the other two 32.2 ms). With 3 backends and 16 clients no herding showed up. BEST was not worse.
  - Memory contributes little: **supported.** V2 (no memory) 32.2 ± 0.1 ms vs V0 35.6 ± 5.8 ms, no meaningful difference.
  - Individual signals are measurable: load-only (V4) matches the baseline (32.2 ms); CPU-only (V3) is meaningfully worse (115.0 ms, even worse than RR's 63.5 ms in S2, with high variance); latency-only (V5) gave 63.2 ms and sent no traffic to C at all (shares 49.8% / 50.2% / 0%). The cause of V5 was not investigated. A plausible reason is that C never gets a latency sample once it is avoided, but this is a guess, not a finding.

## 5. Recommendation

`loadgen recommend` exited 0 with `RECOMMENDED: DYNAMIC_WEIGHTED_SCORING` (full text in `reports/experiments/20261212-0958/recommendation.md`).

- No algorithm was disqualified (0 errors everywhere).
- Mean p95 S2 / S3 (ms): RR 63.48 / 367.81; LAR 47.23 / 32.95; DWS 32.19 / 32.49.
- Only DWS passes both S2 and S3 (within twice the larger sd of the best). LAR fails S2 (+15.04 ms) and S3 (+0.46 ms against a threshold of about 0.08 ms). The S3 gap for LAR is small in absolute terms (0.5 ms) and is flagged mainly because the sds are tiny; in practice LAR and DWS are close in S3.
- S1 flag: none. DWS is not meaningfully worse than RR in S1 (32.47 vs 32.53 ms).
- Applied: `"algorithm": "DYNAMIC_WEIGHTED_SCORING"` in `config/lb.json` and `config/lb-demo.json`. `config/lb-experiment.json` is unchanged. DECISIONS D-031 is for the owner to fill in.

## 6. Threats to validity (EXPERIMENTS §9)

- Single machine: `loadgen`, LB and backends share one CPU (12 logical cores); results apply to this setup only.
- Closed-loop workload (16 concurrent clients); an open-loop workload could rank algorithms differently.
- Simulated work (busy loop plus sleep), not a real application.
- CPU signal scale: process CPU is a fraction of the whole machine, so on 12 logical cores its absolute values are small (relevant to the weak V3 result).
- Untuned parameters: latencyRefMs 200, defaultCapacity 8, EWMA factors and the leader's weights are design choices.
- Small n: three repeats per configuration. The 2 × sd rule is a rule of thumb, not a significance test. With n = 3 the sd itself is poorly estimated; very small sds (for example 0.0 to 0.1 ms) can make tiny differences look meaningful, as with LAR vs DWS in S3.
- Background activity (OS, antivirus, thermal throttling) was not controlled beyond rotation and pauses. The one slow first repeat in V0 (42.3 ms) may be such an effect or a warm-up effect after the S4 backend start.
- Load shape: the S2 and S3 gaps depend on the chosen weakness (C: cpu 6, max 4; B: delay 200). Other degrees of heterogeneity were not tested.
