# Reviewer re-run (Claude Code, 2026-12-20)

Independent re-run of `ManyToManyBench` modes `equiv200` and `block2000` after reviewing the code,
same graph copy, same seeds, same JDK 21, same machine, nothing else running.
Before it: full Engine test suite `mvnw.cmd test` -> 200 tests, 0 failures, 0 errors, 0 skipped
(baseline before MATRIX-M2M-001: 193 tests, all passing; +7 new tests).

| Check | agy run | Re-run |
|---|---|---|
| n=200 single thread, V0 | 173,610 ms | 174,582 ms |
| n=200 single thread, CH_MANY_TO_MANY | 6,142 ms (28.3x) | 6,269 ms (27.8x) |
| n=200 EXACT / TIE / MISMATCH | 39,798 / 2 / 0 | 39,798 / 2 / 0 |
| N=2000 BLOCK, PAIRWISE (11 threads) | 69,208 ms | 77,913 ms |
| N=2000 BLOCK, CH_MANY_TO_MANY (11 threads) | 17,407 ms (3.98x) | 16,419 ms (4.75x) |
| N=2000 EXACT / TIE / MISMATCH | 334,969 / 33 / 0 | 334,969 / 33 / 0 |

Status: VERIFIED for these two configurations (equivalence identical, timings within run-to-run noise).
N=5000 and N=18000 were not re-run.
