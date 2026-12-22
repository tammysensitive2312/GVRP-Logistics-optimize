# SCALE-50K-001 rerun with D5 (unit-consistent penalty) — 2026-12-20T12-33-00Z

Scope: CLUSTER_PARALLEL only, rerun after D5 (KI-035) and the CH_MANY_TO_MANY
not-ready fallback. MONOLITHIC rows are taken from `../2026-12-20T07-23-00Z/runs.csv`
(code path unchanged). Same ScaleBench generator, seeds and `request_sha256`
values per (N, seed). Machine: same as the 07-23-00Z run (i5-11400H, 16 GB).
JVM: `-Xms2g -Xmx6g` for N <= 10000, `-Xms4g -Xmx10g` for N = 50000.
Max iterations 2000, runtime cap 7200 s. All 14 runs `status=ok`,
`assertions_passed=true`.

## Unserved orders (CP new / CP before D5 / MONOLITHIC)

| N | s1 | s2 | s3 | s4 | s5 |
|---|---|---|---|---|---|
| 2000 | 3/3/0 | 9/9/0 | 12/12/13 | 7/7/0 | 10/10/3 |
| 5000 | 26/26/27 | 25/25/27 | 19/19/12 | 17/17/0 | 25/25/25 |
| 10000 | 40/40/39 | 24/24/16 | 25/25/18 | - | - |
| 50000 | 198/197/3006 | - | - | - | - |

D5 did not change unserved counts on any seed (it changed routes: distance
differs by < 0.5%). The remaining CP-vs-MONOLITHIC service gap is attributed
to the count-based vehicle partition (KI-036, docs/research/KNOWN_ISSUES.md),
not to the penalty unit. Status: PARTIALLY_VERIFIED (mechanism verified in
source; per-cluster demand vs capacity only estimated from job counts).

## 50k (seed 1)

| | CP (this run) | MONOLITHIC (07-23-00Z) |
|---|---|---|
| total | 4661.6 s (77.7 min) | 4970.2 s |
| matrix / solve | 380.0 s / 4276.1 s | 377.6 s / 4584.5 s |
| peak heap | 3725 MiB | 9568 MiB |
| served / unserved | 49802 / 198 | 46994 / 3006 |
| distance | 42284.2 km | 76091.0 km |
| CO2 | 6371.1 kg | 11904.9 kg |
| cost | 431.55 M VND | 571.75 M VND |
| vehicles used | 813 / 834 | 834 / 834 |

## Not verified

- Distance and CO2 come from SolutionMetricsCalculator for both modes (same
  evaluator); no independent recomputation from route geometry was done.
- One synthetic instance family; one seed at 50k.
