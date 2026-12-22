# SCALE-50K-001 — Implementation

Date: 2026-12-20. Base: `55bcc52` (uncommitted working tree on `claude/local-optimization-algorithms-61ca4f`).
D1–D4 implemented by agy (`gemini-4-neon-high`) from `GVRP_Benchmark/scale-50k/TASK.md`; reviewed and amended by
Claude (D2 fallback, D5). Design: `design.md`.

## Changes by design item

| Item | Files | What |
|---|---|---|
| D1 | `service/ClusterParallelSolver.java` (new), `service/OptimizationService.java` | Per-cluster jsprit problems on a dedicated bounded pool (`gvrp.solve.cluster-parallelism`, 0 = cores − 1), seed `s + clusterId`, `THREADS=1`, `ITERATIONS=maxIterations` per cluster, same constraints (NoPrunedEdge CRITICAL, MaxDistance HIGH, ClusterRoute guard), shared `SolverDeadline`, aggregated progress, deterministic merge. Vehicles and services are copied so the global VRP keeps its indices for diagnostics. `gvrp.solve.mode` = `CLUSTER_PARALLEL` (default) \| `MONOLITHIC`. Small jobs and `C ≤ 1` keep the monolithic path. Pareto weight points use the same solve. `buildGreenVRP` location lookup changed from O(N²) stream scans to a map (no behaviour change). `RunDiagnostics` phase timings (counts and ms only, no coordinates). |
| D2 | `distance_matrix/DistanceMatrixService.java`, `BlockMatrixProvider.java`, `Impl/ChManyToManyMatrixProvider.java`, `application.properties` | `gvrp.matrix.algorithm` default `CH_MANY_TO_MANY`. Amendment (Claude): `BlockMatrixProvider.isReady()`; when the routing graph is not loaded the service uses the PAIRWISE path, as before the default changed. |
| D3 | `service/OptimizationService.fillLegGeometry` | One task per route on the solver pool; each route's stops written by one thread; route order unchanged. |
| D4 | Engine and Entry `application.properties` | `gvrp.limits.max-orders=50000`, `gvrp.import.max-rows=50000`. Code defaults unchanged (25 000) so existing tests asserting them stay valid. `AppConstant.MAX_ORDER_PAGE_SIZE` unchanged (25 000): a client listing all 50 000 orders needs two pages. |
| D5 | `service/ClusterParallelSolver.unitConsistentObjective` | Per-cluster objective with penalty `(F + 2L)(11 − priority)` in VND (KI-035). Route cost terms identical to jsprit's default. |

## Tests

Added (no existing test modified, disabled or excluded):

- `service/ClusterParallelSolverTest.java` (agy, 12 tests; Claude added
  `doesNotTradeAnUnservedOrderForShorterRoutesWhenPackingIsTight` and `unitConsistentPenaltyExceedsCostOfADedicatedRoute`).
  The packing test fails with jsprit's default objective (1 order unassigned, checked by temporarily disabling the
  D5 line) and passes with D5.
- `distance_matrix/m2m/DistanceMatrixServiceManyToManyTest.notReadyManyToManyProviderFallsBackToPairwisePath` (Claude).
- `bench/ScaleBench.java` (agy): benchmark harness, not a unit test (no `@Test`).

## Security (AGENTS.md §15)

No endpoint, authentication, `permitAll` or tenant-scoping change. No new dependency. Request-size ceilings raised to
50 000 orders by property (recorded in `docs/security/SECURITY_CHECKLIST.md`, audit lead #10). Solver work stays off
the request thread under the existing 7200 s cap; the new pool is bounded and does not use the common pool. New logs
carry counts and timings only. `node tools/check-secrets.mjs`: OK.

## Known issues recorded

KI-034 (MONOLITHIC search corrupted by `maxCosts = 1e9`), KI-035 (unassigned penalty in metres vs VND costs) in
`docs/research/KNOWN_ISSUES.md`.
