# SCALE-50K-001 — Discovery context

Inspected 2026-12-20 on branch `claude/local-optimization-algorithms-61ca4f` at HEAD `55bcc52` plus the uncommitted
MATRIX-M2M-001 changes in this worktree (exact CH many-to-many matrix, `gvrp.matrix.algorithm`, default `PAIRWISE`).

## Current behaviour (with sources)

- Ceilings: `EngineLimits.DEFAULT_MAX_ORDERS = 25_000`, `gvrp.limits.max-orders=25000`, `max-vehicles=5000`,
  `max-runtime-seconds=7200` (GVRP_Engine_API `config/EngineLimits.java:27`, `application.properties:28-35`).
  Entry: `OrderImportService.DEFAULT_MAX_IMPORT_ROWS = 25_000` and `gvrp.import.max-rows=25000`
  (`GVRP_Entry_API/.../OrderImportService.java:54`, `application.properties:82`), `AppConstant.MAX_ORDER_PAGE_SIZE = 25_000`.
- Cluster-first (`OptimizationService.buildClusterAssignmentIfEligible`, lines 197-290): applies when orders ≥
  `CLUSTER_FIRST_ORDER_THRESHOLD` (1 000) and `C = min(ceil(orders / CLUSTER_TARGET_SIZE=150), numVehicles) > 1`.
  K-means → `ClusterMergeService.merge` → `VehicleClusterAssigner.assign`, which returns a cluster for **every**
  vehicle (javadoc "LUÔN đủ entry cho mọi vehicle"); every order gets a cluster id. Applies to both single-objective
  and Pareto branches (line 152-157, PAR-001). D08 README §4.2 still says Pareto uses a dense matrix: doc drift.
- Solve (`optimizeSingleObjective`, lines 297-370): **one** jsprit `VehicleRoutingProblem` with all vehicles and all
  orders, FINITE fleet, `ClusterRouteConstraint` (hard route constraint: job and vehicle cluster must match),
  `NoPrunedEdgeConstraint` (CRITICAL), `MaxDistanceConstraint`. jsprit 1.8: `ITERATIONS` default 2000,
  `THREADS` default 1, `FAST_REGRET`, construction `REGRET_INSERTION`, `SolverDeadline` premature termination.
- Transport costs: `MatrixBasedTransportCosts` over the global `CostMatrix`, index-based on global location indices
  (`GreenVRPCostCalculator.buildPhysicalCostMatrix`), so any subset VRP can reuse it unchanged.
- Post-processing: `assertNoSentinelEdgeTraversed`, `assertMaxDistances`, `SolutionMetricsCalculator.calculate`,
  `extractRouteDetails`, `fillLegGeometry` (sequential loop over routes, one GraphHopper `path()` per leg with
  points + instructions), `UnassignedOrderDiagnosticService.diagnose(vrp, solution, clusters, cancel, 1000)`.
- Matrix: BLOCK layout cost O(N·S). MATRIX-M2M-001 measured CH_MANY_TO_MANY at 7.2 ms/location for N = 18 000
  (129 s, 11 threads) vs PAIRWISE ~0.23 ms/pair·11 threads (`GVRP_Benchmark/results/matrix-m2m/2026-12-20T06-30-00Z`).

## Consequences for 50 000 orders (analysis, not measured)

- Matrix: CH_MANY_TO_MANY ≈ 50 000 × 7.2 ms ≈ 6 min (EXTRAPOLATION from N = 2k/5k/18k, linear fit); PAIRWISE ≈
  7.5 M pairs × 0.23 ms ≈ 29 min (EXTRAPOLATION). BLOCK storage ≈ 136 MB at S = 150, W = 10 (BlockDiagonalCostMatrix javadoc).
- Solver: the monolithic jsprit problem has 50 000 jobs. Each iteration ruins at most 20–70 jobs, so 2 000 iterations
  touch ~0.1–0.3 M job reinsertions over 50 000 jobs — very little search per job (HYPOTHESIS: poor convergence at
  scale). Construction `REGRET_INSERTION` over 50 000 jobs × hundreds of routes is expected to dominate runtime
  (HYPOTHESIS, NOT_VERIFIED; no large-scale solver timing exists in the repository).
- Structure: because every vehicle and every order carries a cluster id and the constraint forbids mixing, the
  clustered problem's feasible set is a Cartesian product of independent per-cluster problems; the objective
  (variable + fixed vehicle costs + unassigned penalties) is a sum over routes/jobs. Solving clusters separately
  therefore searches the same feasible space (PARTIALLY_VERIFIED by static inspection).
  Caveat: jsprit's unassigned-job penalty is derived from the problem's maximum transport cost; in the monolithic
  problem the cross-cluster sentinel (1e9 m) can inflate it (see `NoPrunedEdgeConstraint` javadoc). Per-cluster
  problems compute it from in-cluster costs, so penalty magnitudes differ. Served-order parity must be measured.
- Leg geometry for ~50 000 legs, sequential: ≈ 50 000 × ~5 ms ≈ 4 min (EXTRAPOLATION from MATRIX-TIMING-001 V0).

## Affected areas

`service/OptimizationService.java` (solve orchestration), new per-cluster solve helper, `fillLegGeometry`,
`config/EngineLimits.java`, Engine/Entry `application.properties`, Entry `OrderImportService`, `AppConstant`,
D08 docs and diagrams, SECURITY_CHECKLIST.

## Unanswered decisions

- Fleet shape for synthetic instances (documented generator assumption, open question in request.md).
- Iteration budget per cluster vs global (design decision: keep the configured `maxIterations` per cluster).
