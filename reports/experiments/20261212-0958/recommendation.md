# Recommendation

Recommended default algorithm: **DYNAMIC_WEIGHTED_SCORING**

- Run folder: reports\experiments\20261212-0958
- Label: main
- Reason: the only candidate

## p95 latency (ms), mean ± sd over repeats

| Algorithm | S1 | S2 | S3 | Errors (S1/S2/S3) |
|---|---|---|---|---|
| ROUND_ROBIN | 32.53 ± 0.16 (n=3) | 63.48 ± 0.15 (n=3) | 367.81 ± 8.59 (n=3) | 0/0/0 |
| LEAST_ACTIVE_REQUESTS | 32.33 ± 0.05 (n=3) | 47.23 ± 0.33 (n=3) | 32.95 ± 0.04 (n=3) | 0/0/0 |
| DYNAMIC_WEIGHTED_SCORING | 32.47 ± 0.21 (n=3) | 32.19 ± 0.04 (n=3) | 32.49 ± 0.01 (n=3) | 0/0/0 |

## Disqualified (errors > 0 in S1-S3)

None.

## S2 / S3 pass (mean p95 within 2 x the larger sd of the best)

Best mean p95: S2 32.19 ms, S3 32.49 ms.

| Algorithm | S2 | S3 | Candidate |
|---|---|---|---|
| ROUND_ROBIN | fail (+31.28 ms) | fail (+335.32 ms) | no |
| LEAST_ACTIVE_REQUESTS | fail (+15.04 ms) | fail (+0.46 ms) | no |
| DYNAMIC_WEIGHTED_SCORING | pass (+0.00 ms) | pass (+0.00 ms) | yes |

## S1 check

No flag: DYNAMIC_WEIGHTED_SCORING is not meaningfully worse than ROUND_ROBIN in S1.

Rule of thumb (EXPERIMENTS §7): a difference is meaningful only if larger than twice the larger standard deviation of the two groups; with 3 repeats this is not a formal significance test. This tool does not edit any config file.
